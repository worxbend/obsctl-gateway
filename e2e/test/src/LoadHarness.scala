package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.testkit.FakeObsServer
import java.io.PrintStream
import java.lang.management.ManagementFactory
import java.nio.file.{Files, Path}
import java.security.SecureRandom
import java.time.Duration
import java.util.{Base64, Locale}
import scala.annotation.tailrec
import scala.util.control.NonFatal

/** N obs-websocket clients against an in-process `LocalStack`, or against an address the caller already started.
  * Measures added round-trip latency, handshake times and process memory. Does not open a real OBS, and does not log
  * passwords or frame bodies.
  *
  * `./mill e2e.test.runMain com.worxbend.obsctl.e2e.LoadHarness --duration 30m` is the 30-minute S6 soak.
  */
object LoadHarness:
  val SoakCommand: String =
    "./mill e2e.test.runMain com.worxbend.obsctl.e2e.LoadHarness --clients 8 --events-per-second 20 --duration 30m"

  val Usage: String =
    s"""usage: LoadHarness [--address ws://host:port] [--clients N]
       |                  [--events-per-second N] [--requests N] --duration 30m
       |  default: an in-process LocalStack on 127.0.0.1, 8 clients, 20 events/s, 100 requests
       |  --address dials a LocalStack or a fake that is already running.
       |  This process does not open OBS and does not emit.
       |  The password for --address is ${LocalStack.GatewayPasswordVariable} and is never printed.
       |  The in-process relay allows 16 client sessions by default.
       |  30-minute S6 soak:
       |  $SoakCommand
       |""".stripMargin

  final case class Plan(clients: Int, eventsPerSecond: Int, duration: Duration, requestSamples: Int)

  /** Numbers from one run. `addedLatencyP95Millis` is empty when there was no direct OBS to subtract. */
  final case class Report(
    clients:                          Int,
    eventsPerSecond:                  Int,
    durationMillis:                   Long,
    addedLatencyP95Millis:            Option[Double],
    roundTripP95Millis:               Double,
    directRoundTripP95Millis:         Option[Double],
    helloAfterUpgradeMaxMillis:       Double,
    identifiedAfterIdentifyMaxMillis: Double,
    eventsReceived:                   Long,
    fewestEvents:                     Long,
    droppedSessions:                  Int,
    heapBeforeBytes:                  Long,
    heapAfterBytes:                   Long,
    rssBeforeBytes:                   Option[Long],
    rssAfterBytes:                    Option[Long],
  )

  def main(args: Array[String]): Unit =
    sys.exit(serve(args = args.toSeq, environment = sys.env, out = System.out, err = System.err))

  def serve(args: Seq[String], environment: Map[String, String], out: PrintStream, err: PrintStream): Int =
    parse(args = args, draft = DefaultDraft) match
      case Left(problem) =>
        err.println(problem)
        err.println(Usage)
        UsageError
      case Right(command) =>
        invoked(command = command, environment = environment) match
          case Left(problem) =>
            err.println(problem)
            Failed
          case Right(report) =>
            out.println(format(report = report))
            Succeeded

  /** In-process loopback stack. The passwords it generates are not printed. */
  def runLocal(plan: Plan): Either[String, Report] =
    validate(plan = plan).flatMap { checked =>
      val gateway = Sensitive(randomSecret())
      val obs     = Sensitive(randomSecret())
      val secrets = Seq(gateway, obs)
      LocalStack
        .run(
          options         = StackOptions(obs = ObsTarget.Fake, host = LocalStack.DefaultHost, plainPort = 0),
          gatewayPassword = gateway,
          environment     = Map(LocalStack.ObsPasswordVariable -> obs.reveal),
        ) { stack =>
          measure(
            plan      = checked,
            clientUrl = stack.clientUrl,
            gateway   = gateway,
            direct    = stack.fakeObs.map(fake => Direct(url = fake.url, password = obs, fake = fake)),
          )
        }
        .flatMap(identity)
        .left
        .map(problem => scrub(text = problem, secrets = secrets))
    }

  /** Clients only. `address` is a LocalStack or a fake the caller started; this process does not emit and does not
    * open OBS, so added latency is not computed.
    */
  def runAt(address: String, password: Sensitive[String], plan: Plan): Either[String, Report] =
    validate(plan = plan).flatMap { checked =>
      measure(plan = checked, clientUrl = address, gateway = password, direct = None)
    }

  def format(report: Report): String =
    s"""clients: ${report.clients}
       |eventsPerSecond: ${report.eventsPerSecond}
       |durationMillis: ${report.durationMillis}
       |addedLatencyP95Millis: ${millis(amount = report.addedLatencyP95Millis)}
       |roundTripP95Millis: ${millis(amount = report.roundTripP95Millis)}
       |directRoundTripP95Millis: ${millis(amount = report.directRoundTripP95Millis)}
       |helloAfterUpgradeMaxMillis: ${millis(amount = report.helloAfterUpgradeMaxMillis)}
       |identifiedAfterIdentifyMaxMillis: ${millis(amount = report.identifiedAfterIdentifyMaxMillis)}
       |eventsReceived: ${report.eventsReceived}
       |fewestEvents: ${report.fewestEvents}
       |droppedSessions: ${report.droppedSessions}
       |heapBeforeBytes: ${report.heapBeforeBytes}
       |heapAfterBytes: ${report.heapAfterBytes}
       |rssBeforeBytes: ${bytes(amount = report.rssBeforeBytes)}
       |rssAfterBytes: ${bytes(amount = report.rssAfterBytes)}
       |""".stripMargin

  private enum Command:
    case Local(plan: Plan)
    case At(address: String, plan: Plan)

  final private case class Direct(url: String, password: Sensitive[String], fake: FakeObsServer)

  final private case class Opened(
    clients:                          Vector[MeterClient],
    helloAfterUpgradeMaxMillis:       Double,
    identifiedAfterIdentifyMaxMillis: Double,
  )

  final private case class Memory(
    heapBeforeBytes: Long,
    heapAfterBytes:  Long,
    rssBeforeBytes:  Option[Long],
    rssAfterBytes:   Option[Long],
  )

  final private case class Latency(gatewayP95Millis: Double, directP95Millis: Option[Double])

  final private case class Draft(
    address:         Option[String],
    clients:         Int,
    eventsPerSecond: Int,
    duration:        Option[Duration],
    requestSamples:  Int,
  )

  private val Succeeded  = 0
  private val Failed     = 1
  private val UsageError = 2

  private val DefaultClients         = 8
  private val DefaultEventsPerSecond = 20
  private val DefaultRequestSamples  = 100
  private val NoEvents               = 0L
  private val InputVolumeMeters      = 1L << 16
  private val LatencyWarmup          = 10
  private val P95                    = 0.95
  private val NanosPerMilli          = 1_000_000.0
  private val SecretBytes            = 18
  private val MemoryWarmup           = Duration.ofSeconds(15)
  private val SettleMillis           = 50L
  private val BytesPerKilobyte       = 1024L

  // Sixteen small inputs, so a client or a queue that keeps every frame grows the heap by more than the soak ceiling.
  private val MeterPayload: String =
    val input = """{"name":"mic","magnitude":[-20.0,-20.0],"peak":[-18.0,-18.0]}"""
    s"""{"inputs":[${Vector.fill(16)(input).mkString(",")}]}"""

  private val DurationText = """(\d+)(s|m)""".r

  private val DefaultDraft = Draft(
    address         = None,
    clients         = DefaultClients,
    eventsPerSecond = DefaultEventsPerSecond,
    duration        = None,
    requestSamples  = DefaultRequestSamples,
  )

  private def invoked(command: Command, environment: Map[String, String]): Either[String, Report] =
    command match
      case Command.Local(plan)       => runLocal(plan = plan)
      case Command.At(address, plan) =>
        environment.get(LocalStack.GatewayPasswordVariable) match
          case None           => Left(s"--address needs ${LocalStack.GatewayPasswordVariable}")
          case Some(password) =>
            val secret = Sensitive(password)
            runAt(address = address, password = secret, plan = plan).left.map(problem =>
              scrub(text = problem, secrets = Seq(secret))
            )

  private def measure(plan: Plan, clientUrl: String, gateway: Sensitive[String], direct: Option[Direct])
    : Either[String, Report] =
    for
      _            <- warmup(url = clientUrl, password = gateway)
      directMillis <- directP95(direct = direct, samples = plan.requestSamples)
      opened       <- openClients(url = clientUrl, password = gateway, count = plan.clients)
      report       <- withClients(opened = opened) { live =>
                  through(plan = plan, opened = live, direct = direct, directMillis = directMillis)
                }
    yield report

  private def through(plan: Plan, opened: Opened, direct: Option[Direct], directMillis: Option[Double])
    : Either[String, Report] =
    opened.clients match
      case first +: _ =>
        for
          samples <- latency(client = first, samples = plan.requestSamples)
          memory  <- soak(fake = direct.map(_.fake), plan = plan)
        yield
          val gateway = p95Millis(samples = samples)
          assemble(
            plan    = plan,
            opened  = opened,
            latency = Latency(gatewayP95Millis = gateway, directP95Millis = directMillis),
            memory  = memory,
          )
      case _ => Left("no client connected")

  private def assemble(plan: Plan, opened: Opened, latency: Latency, memory: Memory): Report =
    val counts = opened.clients.map(_.receivedEvents)
    Report(
      clients                          = plan.clients,
      eventsPerSecond                  = plan.eventsPerSecond,
      durationMillis                   = plan.duration.toMillis,
      addedLatencyP95Millis            = latency.directP95Millis.map(baseline => latency.gatewayP95Millis - baseline),
      roundTripP95Millis               = latency.gatewayP95Millis,
      directRoundTripP95Millis         = latency.directP95Millis,
      helloAfterUpgradeMaxMillis       = opened.helloAfterUpgradeMaxMillis,
      identifiedAfterIdentifyMaxMillis = opened.identifiedAfterIdentifyMaxMillis,
      eventsReceived                   = counts.sum,
      fewestEvents                     = counts.min,
      droppedSessions                  = opened.clients.count(_.wasDropped),
      heapBeforeBytes                  = memory.heapBeforeBytes,
      heapAfterBytes                   = memory.heapAfterBytes,
      rssBeforeBytes                   = memory.rssBeforeBytes,
      rssAfterBytes                    = memory.rssAfterBytes,
    )

  private def warmup(url: String, password: Sensitive[String]): Either[String, Unit] =
    MeterClient.open(url = url, password = password, subscriptions = NoEvents).flatMap { client =>
      val once = client.roundTrip()
      client.finish()
      once.map(_ => ())
    }

  private def directP95(direct: Option[Direct], samples: Int): Either[String, Option[Double]] =
    direct match
      case None         => Right(None)
      case Some(target) =>
        baseline(url = target.url, password = target.password, samples = samples).map(Some(_))

  private def baseline(url: String, password: Sensitive[String], samples: Int): Either[String, Double] =
    MeterClient.open(url = url, password = password, subscriptions = NoEvents).flatMap { client =>
      val timed = latency(client = client, samples = samples)
      client.finish()
      timed.map(nanos => p95Millis(samples = nanos))
    }

  private def openClients(url: String, password: Sensitive[String], count: Int): Either[String, Opened] =
    openAll(url = url, password = password, count = count, acc = Vector.empty).map { clients =>
      Opened(
        clients                          = clients,
        helloAfterUpgradeMaxMillis       = clients.map(_.helloMillis).max,
        identifiedAfterIdentifyMaxMillis = clients.map(_.identifiedMillis).max,
      )
    }

  @tailrec
  private def openAll(url: String, password: Sensitive[String], count: Int, acc: Vector[MeterClient])
    : Either[String, Vector[MeterClient]] =
    if count == 0 then Right(acc)
    else
      MeterClient.open(url = url, password = password, subscriptions = InputVolumeMeters) match
        case Left(problem) =>
          acc.foreach(_.finish())
          Left(problem)
        case Right(client) => openAll(url = url, password = password, count = count - 1, acc = acc :+ client)

  private def withClients[A](opened: Opened)(body: Opened => Either[String, A]): Either[String, A] =
    try body(opened)
    finally opened.clients.foreach(_.finish())

  private def latency(client: MeterClient, samples: Int): Either[String, Vector[Long]] =
    roundTrips(client = client, count = LatencyWarmup, acc = Vector.empty).flatMap(_ =>
      roundTrips(client = client, count = samples, acc = Vector.empty)
    )

  @tailrec
  private def roundTrips(client: MeterClient, count: Int, acc: Vector[Long]): Either[String, Vector[Long]] =
    if count == 0 then Right(acc)
    else
      client.roundTrip() match
        case Left(problem) => Left(problem)
        case Right(nanos)  => roundTrips(client = client, count = count - 1, acc = acc :+ nanos)

  private def p95Millis(samples: Vector[Long]): Double =
    val sorted = samples.sorted
    val index  = math.ceil(sorted.length * P95).toInt - 1
    sorted(math.max(index, 0)).toDouble / NanosPerMilli

  private def soak(fake: Option[FakeObsServer], plan: Plan): Either[String, Memory] =
    if plan.duration.isZero then Right(snapshot())
    else
      val source = fake.filter(_ => plan.eventsPerSecond > 0)
      val warmed = plan.duration.compareTo(MemoryWarmup) > 0
      val first  = if warmed then MemoryWarmup else plan.duration
      val rest   = if warmed then plan.duration.minus(MemoryWarmup) else Duration.ZERO
      if !paced(source = source, eventsPerSecond = plan.eventsPerSecond, duration = first) then
        Left("the soak was interrupted")
      else
        val before = settled()
        if rest.isZero then Right(span(before = before, after = before))
        else if !paced(source = source, eventsPerSecond = plan.eventsPerSecond, duration = rest) then
          Left("the soak was interrupted")
        else Right(span(before = before, after = settled()))

  private def paced(source: Option[FakeObsServer], eventsPerSecond: Int, duration: Duration): Boolean =
    source match
      case Some(fake) if eventsPerSecond > 0 =>
        val start = System.nanoTime()
        tick(
          fake          = fake,
          intervalNanos = 1_000_000_000L / eventsPerSecond,
          nextAt        = start,
          deadline      = start + duration.toNanos,
        )
      case Some(_) | None => sleep(duration = duration)

  @tailrec
  private def tick(fake: FakeObsServer, intervalNanos: Long, nextAt: Long, deadline: Long): Boolean =
    if nextAt >= deadline then true
    else
      val now = System.nanoTime()
      val due = if nextAt < now then now else nextAt
      if due >= deadline then true
      else
        val wait = due - now
        if wait > 0 && !sleep(duration = Duration.ofNanos(wait)) then false
        else if System.nanoTime() >= deadline then true
        else
          emitMeter(fake = fake)
          val following = due + intervalNanos
          val next      = if following < System.nanoTime() then System.nanoTime() + intervalNanos else following
          tick(fake      = fake, intervalNanos = intervalNanos, nextAt = next, deadline = deadline)

  private def emitMeter(fake: FakeObsServer): Unit =
    val _ = fake.emit(eventType = "InputVolumeMeters", eventIntent = InputVolumeMeters, eventData = MeterPayload)

  // HotSpot usually publishes the reclaimed heap only after a second collection.
  private def settled(): Memory =
    System.gc()
    val _ = sleep(duration = Duration.ofMillis(SettleMillis))
    System.gc()
    snapshot()

  private def snapshot(): Memory =
    val heap = ManagementFactory.getMemoryMXBean.getHeapMemoryUsage.getUsed
    val rss  = rssBytes()
    Memory(heapBeforeBytes = heap, heapAfterBytes = heap, rssBeforeBytes = rss, rssAfterBytes = rss)

  private def span(before: Memory, after: Memory): Memory =
    before.copy(heapAfterBytes = after.heapBeforeBytes, rssAfterBytes = after.rssBeforeBytes)

  private def rssBytes(): Option[Long] =
    val path = Path.of("/proc/self/status")
    try
      if !Files.isReadable(path) then None
      else
        Files
          .readString(path)
          .linesIterator
          .find(_.startsWith("VmRSS:"))
          .flatMap(line => line.split("\\s+").lift(1))
          .flatMap(_.toLongOption)
          .map(_ * BytesPerKilobyte)
    catch case NonFatal(_) => None

  private def sleep(duration: Duration): Boolean =
    try
      Thread.sleep(duration)
      true
    catch
      case _: InterruptedException =>
        Thread.currentThread().interrupt()
        false

  private def validate(plan: Plan): Either[String, Plan] =
    if plan.clients < 1 then Left("clients must be at least 1")
    else if plan.eventsPerSecond < 0 then Left("events per second must be 0 or more")
    else if plan.duration.isNegative then Left("duration must not be negative")
    else if plan.requestSamples < 1 then Left("requests must be at least 1")
    else Right(plan)

  @tailrec
  private def parse(args: Seq[String], draft: Draft): Either[String, Command] =
    args match
      case Seq()                      => command(draft = draft)
      case "--address" +: url +: rest =>
        if url.isEmpty || url.startsWith("-") then Left("--address needs a ws:// URL")
        else parse(args = rest, draft = draft.copy(address = Some(url)))
      case "--clients" +: number +: rest =>
        positive(flag = "--clients", text = number) match
          case Left(problem) => Left(problem)
          case Right(count)  => parse(args = rest, draft = draft.copy(clients = count))
      case "--events-per-second" +: number +: rest =>
        nonNegative(flag = "--events-per-second", text = number) match
          case Left(problem) => Left(problem)
          case Right(rate)   => parse(args = rest, draft = draft.copy(eventsPerSecond = rate))
      case "--requests" +: number +: rest =>
        positive(flag = "--requests", text = number) match
          case Left(problem) => Left(problem)
          case Right(count)  => parse(args = rest, draft = draft.copy(requestSamples = count))
      case "--duration" +: text +: rest =>
        parseDuration(text = text) match
          case Left(problem) => Left(problem)
          case Right(length) => parse(args = rest, draft = draft.copy(duration = Some(length)))
      case other +: _ => Left(s"unknown or incomplete argument '$other'")

  private def command(draft: Draft): Either[String, Command] =
    draft.duration match
      case None           => Left("--duration is required, for example 30m")
      case Some(duration) =>
        val plan = Plan(
          clients         = draft.clients,
          eventsPerSecond = draft.eventsPerSecond,
          duration        = duration,
          requestSamples  = draft.requestSamples,
        )
        draft.address match
          case None          => Right(Command.Local(plan = plan))
          case Some(address) => Right(Command.At(address = address, plan = plan))

  private def positive(flag: String, text: String): Either[String, Int] =
    text.toIntOption.filter(_ >= 1).toRight(s"$flag takes a number that is 1 or more, not '$text'")

  private def nonNegative(flag: String, text: String): Either[String, Int] =
    text.toIntOption.filter(_ >= 0).toRight(s"$flag takes a number that is 0 or more, not '$text'")

  private def parseDuration(text: String): Either[String, Duration] =
    text match
      case DurationText(number, unit) =>
        number.toLongOption.filter(_ > 0) match
          case None         => Left(s"--duration must be positive, not '$text'")
          case Some(amount) =>
            unit match
              case "s" => finite(length = Duration.ofSeconds(amount), text = text)
              case "m" => finite(length = Duration.ofMinutes(amount), text = text)
              case _   => Left(s"--duration takes a positive time like 30m or 120s, not '$text'")
      case _ => Left(s"--duration takes a positive time like 30m or 120s, not '$text'")

  private def finite(length: => Duration, text: String): Either[String, Duration] =
    try Right(length)
    catch case NonFatal(_) => Left(s"--duration is too large: '$text'")

  private def randomSecret(): String =
    val bytes = new Array[Byte](SecretBytes)
    SecureRandom().nextBytes(bytes)
    Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)

  private def scrub(text: String, secrets: Seq[Sensitive[String]]): String =
    secrets.foldLeft(text)((message, secret) => message.replace(secret.reveal, Sensitive.Redacted))

  private def millis(amount: Double): String = String.format(Locale.ROOT, "%.3f", amount)

  private def millis(amount: Option[Double]): String = amount.fold("n/a")(millis)

  private def bytes(amount: Option[Long]): String = amount.fold("n/a")(_.toString)
