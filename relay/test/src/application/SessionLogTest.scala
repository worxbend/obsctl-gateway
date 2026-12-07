package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.relay.RelayConfigFixture.Password
import com.worxbend.obsctl.relay.domain.ClientRefusal
import java.time.{Clock, Duration, Instant, ZoneId, ZoneOffset}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.{Handler, Level, Logger, LogRecord}
import scala.jdk.CollectionConverters.*
import wvlet.uni.test.*

class SessionLogTest extends UniTest:
  private val SessionId = "00000000000000000000000000000001"

  private def logged(body: => Unit): Vector[String] =
    val records = ConcurrentLinkedQueue[String]()
    val handler = new Handler:
      setLevel(Level.ALL)
      override def publish(record: LogRecord): Unit = records.add(record.getMessage): Unit
      override def flush(): Unit                    = ()
      override def close(): Unit                    = ()
    val _    = wvlet.uni.log.Logger.rootLogger
    val root = Logger.getLogger("")
    root.addHandler(handler)
    try
      body
      records.asScala.toVector
    finally root.removeHandler(handler)

  private def log(clock: Clock = Clock.systemUTC(), interval: Duration = Duration.ofHours(1)): SessionLog =
    SessionLog(interval = interval, clock = clock)

  test("an ended session line carries the session id and the counters") {
    val sessionLog = log()
    val lines      = logged {
      sessionLog.sessionOpened(session = SessionId)
      sessionLog.countFrame(utf8Bytes  = 4L)
      sessionLog.sessionEnded(session  = SessionId)
    }
    lines shouldBe Vector(
      s"session=$SessionId event=opened sessionsOpened=1 sessionsClosed=0 frames=0 bytes=0",
      s"session=$SessionId event=ended sessionsOpened=1 sessionsClosed=1 frames=1 bytes=4",
    )
  }

  test("the interval line carries an open session id when the clock advances") {
    val clock      = ManualClock(start = Instant.parse("2026-01-01T00:00:00Z"))
    val sessionLog = log(clock = clock, interval = Duration.ofSeconds(60))
    sessionLog.sessionOpened(session = SessionId)
    clock.advance(by                 = Duration.ofSeconds(59))
    logged(sessionLog.logIntervalIfDue()).exists(_.contains("event=interval")) shouldBe false
    clock.advance(by = Duration.ofSeconds(1))
    logged(sessionLog.logIntervalIfDue()) shouldBe Vector(
      s"session=$SessionId event=interval sessionsOpened=1 sessionsClosed=0 frames=0 bytes=0"
    )
    logged(sessionLog.logIntervalIfDue()).exists(_.contains("event=interval")) shouldBe false
  }

  test("an interval with no open session is one line for session -") {
    val clock      = ManualClock(start = Instant.parse("2026-01-01T00:00:00Z"))
    val sessionLog = log(clock = clock, interval = Duration.ofSeconds(30))
    clock.advance(by = Duration.ofSeconds(30))
    val lines      = logged(sessionLog.logIntervalIfDue())
    lines shouldBe Vector("session=- event=interval sessionsOpened=0 sessionsClosed=0 frames=0 bytes=0")
    lines.mkString.contains("\n") shouldBe false
  }

  test("a refusal line keeps the reason and the caller") {
    ClientRefusal.values.foreach { refusal =>
      val reason = refusal.productPrefix
      val lines  = logged {
        log().refused(session = SessionLog.NoSession, reason = reason, caller = "198.51.100.21")
      }
      lines shouldBe Vector(
        "session=- event=refused sessionsOpened=0 sessionsClosed=0 frames=0 bytes=0 " +
          s"caller=198.51.100.21 reason=$reason refusal.$reason=1"
      )
    }
    val sessionLog = log()
    val lines      = logged {
      sessionLog.refused(session = SessionLog.NoSession, reason = "SessionLimit", caller      = "198.51.100.21")
      sessionLog.refused(session = SessionLog.NoSession, reason = "AddressNotAllowed", caller = "198.51.100.21")
    }
    lines(1) shouldBe
      "session=- event=refused sessionsOpened=0 sessionsClosed=0 frames=0 bytes=0 " +
      "caller=198.51.100.21 reason=AddressNotAllowed refusal.AddressNotAllowed=1 refusal.SessionLimit=1"
  }

  test("a refusal line drops a reason that is not a token, and never the password fixture") {
    val sessionLog = log()
    val lines      = logged {
      sessionLog.refused(session = Password, reason = Password, caller = Password)
      sessionLog.refused(
        session = SessionLog.NoSession,
        reason  = "AddressNotAllowed",
        caller  = s"198.51.100.21\n$Password",
      )
    }
    val text = lines.mkString
    text shouldNotContain Password
    text shouldNotContain "\n"
    lines shouldBe Vector(
      "session=unlisted event=refused sessionsOpened=0 sessionsClosed=0 frames=0 bytes=0 " +
        "caller=unlisted reason=unlisted refusal.unlisted=1",
      "session=- event=refused sessionsOpened=0 sessionsClosed=0 frames=0 bytes=0 " +
        "caller=unlisted reason=AddressNotAllowed refusal.AddressNotAllowed=1 refusal.unlisted=1",
    )
  }

final private class ManualClock(start: Instant) extends Clock:
  private val now = AtomicReference(start)

  def getZone: ZoneId = ZoneOffset.UTC

  override def withZone(zone: ZoneId): Clock = this

  override def instant(): Instant = now.get()

  def advance(by: Duration): Unit =
    val _ = now.updateAndGet(_.plus(by))
