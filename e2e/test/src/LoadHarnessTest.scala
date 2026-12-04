package com.worxbend.obsctl.e2e

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import wvlet.uni.test.*

/** S5 and the 2-minute S6 shape. Both assert timing or run long, so they stay behind `OBSCTL_SLOW` (SPEC 10). */
class LoadHarnessTest extends UniTest:
  private val slowTestsEnabled = sys.env.get("OBSCTL_SLOW").contains("1")

  private val AddedLatencyBoundMillis = 10.0
  private val HelloBoundMillis        = 100.0
  private val IdentifiedBoundMillis   = 500.0
  private val ShortRunCeilingMillis   = 30_000L

  private val SoakClients           = 8
  private val EventsPerSecond       = 20
  private val Soak                  = Duration.ofMinutes(2)
  private val SoakFloor             = 0.90
  private val MemoryCeilingBytes    = 8L * 1024 * 1024
  private val SoakMinimumWallMillis = 110_000L

  test("a missing duration is refused and the usage names the 30-minute command") {
    val err  = ByteArrayOutputStream()
    val code =
      LoadHarness.serve(args = Seq.empty, environment = Map.empty, out = mute, err = PrintStream(err, true, UTF_8))
    code shouldBe 2
    err.toString(UTF_8) shouldContain LoadHarness.SoakCommand
  }

  test("an unknown argument is a usage error") {
    val err  = ByteArrayOutputStream()
    val code =
      LoadHarness.serve(args = Seq("--nope"), environment = Map.empty, out = mute, err = PrintStream(err, true, UTF_8))
    code shouldBe 2
    err.toString(UTF_8).contains("unknown or incomplete argument '--nope'") shouldBe true
  }

  test("S5: on loopback the gateway adds under 10 ms p95, Hello within 100 ms, Identified within 500 ms") {
    if !slowTestsEnabled then skip("asserts timing; set OBSCTL_SLOW=1")
    val started = System.nanoTime()
    val report  = run(plan =
      LoadHarness.Plan(clients = 1, eventsPerSecond = 0, duration = Duration.ZERO, requestSamples = 100)
    )
    val elapsed = (System.nanoTime() - started) / 1_000_000L
    println(LoadHarness.format(report = report))
    if elapsed > ShortRunCeilingMillis then fail(s"S5 took $elapsed ms; it must stay short")
    val added = report.addedLatencyP95Millis match
      case Some(millis) => millis
      case None         => fail("no direct round trip, so added latency was not measured")
    expectBelow(label = "added latency p95", measured = added, bound = AddedLatencyBoundMillis)
    expectWithin(
      label    = "Hello after the upgrade",
      measured = report.helloAfterUpgradeMaxMillis,
      bound    = HelloBoundMillis,
    )
    expectWithin(
      label    = "Identified after Identify",
      measured = report.identifiedAfterIdentifyMaxMillis,
      bound    = IdentifiedBoundMillis,
    )
  }

  test("S6: eight clients at 20 events per second for 2 minutes drop no session and memory stays bounded") {
    if !slowTestsEnabled then skip("runs for 2 minutes; set OBSCTL_SLOW=1")
    val started = System.nanoTime()
    val report  = run(plan =
      LoadHarness.Plan(
        clients         = SoakClients,
        eventsPerSecond = EventsPerSecond,
        duration        = Soak,
        requestSamples  = 20,
      )
    )
    val elapsed = (System.nanoTime() - started) / 1_000_000L
    println(LoadHarness.format(report = report))
    if elapsed < SoakMinimumWallMillis then fail(s"the run returned in $elapsed ms, not 2 minutes")
    report.clients shouldBe SoakClients
    report.eventsPerSecond shouldBe EventsPerSecond
    report.durationMillis shouldBe Soak.toMillis
    report.droppedSessions shouldBe 0
    val perClient = Soak.toSeconds * EventsPerSecond
    val floor     = (perClient * SoakFloor).toLong
    if report.fewestEvents < floor then
      fail(s"fewest events ${report.fewestEvents}; expected at least $floor at $EventsPerSecond/s")
    // A retained copy of every meter frame is about 19 MiB over this window. Growth past 8 MiB is not flat.
    val growth = report.heapAfterBytes - report.heapBeforeBytes
    if growth >= MemoryCeilingBytes then fail(s"heap grew $growth bytes; ceiling is $MemoryCeilingBytes")
  }

  private def mute: PrintStream = PrintStream(ByteArrayOutputStream())

  private def run(plan: LoadHarness.Plan): LoadHarness.Report =
    LoadHarness.runLocal(plan = plan).fold(problem => fail(problem), identity)

  private def expectBelow(label: String, measured: Double, bound: Double): Unit =
    if measured >= bound then fail(s"$label was $measured ms; bound is under $bound ms")

  private def expectWithin(label: String, measured: Double, bound: Double): Unit =
    if measured < 0 || measured > bound then fail(s"$label was $measured ms; bound is $bound ms")
