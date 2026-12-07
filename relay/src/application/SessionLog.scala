package com.worxbend.obsctl.relay.application

import java.time.{Clock, Duration}
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.jdk.CollectionConverters.*
import wvlet.uni.log.LogSupport

/** Counters on one line. A value that is not a session id, a reason token, or an address is written as `unlisted`,
  * so a password, a frame, or a newline cannot land in the log or split the line.
  */
final class SessionLog(interval: Duration, clock: Clock) extends LogSupport:
  private val opened       = AtomicLong(0L)
  private val closed       = AtomicLong(0L)
  private val frames       = AtomicLong(0L)
  private val bytes        = AtomicLong(0L)
  private val refusals     = ConcurrentHashMap[String, AtomicLong]()
  private val openSessions = ConcurrentHashMap.newKeySet[String]()
  private val lastEmitted  = AtomicReference(clock.instant())
  private val running      = AtomicBoolean(false)
  private val worker       = AtomicReference[Option[Thread]](None)

  def sessionOpened(session: String): Unit =
    val _ = opened.incrementAndGet()
    remember(session = session)
    write(session    = session, event = "opened", caller = None, reason = None)

  def sessionEnded(session: String): Unit =
    val _ = closed.incrementAndGet()
    val _ = openSessions.remove(sessionToken(session = session))
    write(session = session, event = "ended", caller = None, reason = None)

  def countFrame(utf8Bytes: Long): Unit =
    val _ = frames.incrementAndGet()
    val _ = bytes.addAndGet(utf8Bytes)

  def refused(session: String, reason: String, caller: String): Unit =
    record(session = session, reason = reason, caller = Some(caller))

  def refused(session: String, reason: String): Unit =
    record(session = session, reason = reason, caller = None)

  /** Logs the counters when `clock` has moved at least `interval` since the previous interval line. Does not sleep. */
  def logIntervalIfDue(): Unit =
    val now      = clock.instant()
    val previous = lastEmitted.get()
    if Duration.between(previous, now).compareTo(interval) >= 0 && lastEmitted.compareAndSet(previous, now) then
      emitInterval()

  def start(): Unit =
    if running.compareAndSet(false, true) then
      val thread = Thread.ofVirtual().name("session-log").unstarted(() => loop())
      worker.set(Some(thread))
      thread.start()

  def stop(): Unit =
    running.set(false)
    worker.get().foreach { thread =>
      thread.interrupt()
      thread.join(SessionLog.StopJoin): Unit
    }

  private def record(session: String, reason: String, caller: Option[String]): Unit =
    val token = incrementRefusal(reason = reason)
    write(session = session, event = "refused", caller = caller, reason = Some(token))

  private def remember(session: String): Unit =
    val token = sessionToken(session = session)
    if token != SessionLog.NoSession && token != SessionLog.Unlisted then
      val _ = openSessions.add(token)

  private def emitInterval(): Unit =
    val ids = openSessions.asScala.toVector.sorted
    if ids.isEmpty then write(session = SessionLog.NoSession, event = "interval", caller = None, reason = None)
    else ids.foreach(id => write(session = id, event = "interval", caller = None, reason = None))

  private def loop(): Unit =
    while running.get() do
      try
        Thread.sleep(interval)
        if running.get() then logIntervalIfDue()
      catch case _: InterruptedException => ()

  private def incrementRefusal(reason: String): String =
    val token   = reasonToken(reason = reason)
    val counter = refusals.computeIfAbsent(token, _ => AtomicLong(0L))
    val _       = counter.incrementAndGet()
    token

  private def write(session: String, event: String, caller: Option[String], reason: Option[String]): Unit =
    info(line(session = session, event = event, caller = caller, reason = reason))

  private def line(session: String, event: String, caller: Option[String], reason: Option[String]): String =
    val callerText    = caller.fold("")(value => s" caller=${callerToken(caller = value)}")
    val reasonText    = reason.fold("")(value => s" reason=${reasonToken(reason = value)}")
    val renderedCount = renderedRefusals()
    s"session=${sessionToken(session = session)} event=$event " +
      s"sessionsOpened=${opened.get()} sessionsClosed=${closed.get()} frames=${frames.get()} bytes=${bytes.get()}" +
      s"$callerText$reasonText$renderedCount"

  private def renderedRefusals(): String =
    refusals.asScala.toVector
      .sortBy((name, _) => name)
      .map((name, count) => s" refusal.$name=${count.get()}")
      .mkString

  private def sessionToken(session: String): String = session match
    case SessionLog.NoSession     => SessionLog.NoSession
    case SessionLog.SessionText() => session
    case _                        => SessionLog.Unlisted

  private def reasonToken(reason: String): String = reason match
    case SessionLog.Token() => reason
    case _                  => SessionLog.Unlisted

  private def callerToken(caller: String): String = caller match
    case SessionLog.Address() => caller
    case _                    => SessionLog.Unlisted

object SessionLog:
  val NoSession: String = "-"

  private[application] val Unlisted: String = "unlisted"

  private val SessionText = "[0-9a-f]{32}".r
  private val Token       = "[A-Za-z][A-Za-z0-9]*".r
  private val Address     = "[A-Za-z0-9.:]+".r
  private val StopJoin    = Duration.ofSeconds(2)
