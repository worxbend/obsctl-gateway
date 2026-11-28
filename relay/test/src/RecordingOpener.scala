package com.worxbend.obsctl.relay

import com.worxbend.obsctl.relay.domain.{ClientSession, IdentifiedClient, SessionOpener, UpstreamSession}
import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit}

/** Stands behind `SessionOpener` until T1.11: records each session it is asked to open, and lets the test answer it. */
final class RecordingOpener extends SessionOpener:
  private val opened = LinkedBlockingQueue[RecordingOpener.Opened]()

  def open(client: IdentifiedClient, session: ClientSession): UpstreamSession =
    val upstream = RecordingOpener.RecordingUpstream()
    opened.put(RecordingOpener.Opened(client = client, session = session, upstream = upstream))
    upstream

  /** The next session the relay asked to open. */
  def nextOpened(): RecordingOpener.Opened =
    Option(opened.poll(RecordingOpener.TimeoutMillis, TimeUnit.MILLISECONDS))
      .getOrElse(throw AssertionError("no session was opened"))

  def hasOpened: Boolean = !opened.isEmpty

object RecordingOpener:
  private val TimeoutMillis = 5000L

  final case class Opened(client: IdentifiedClient, session: ClientSession, upstream: RecordingUpstream)

  /** What the client sent upstream, and whether the upstream was told to close. */
  final class RecordingUpstream extends UpstreamSession:
    private val frames = LinkedBlockingQueue[String]()
    private val closed = CountDownLatch(1)

    def send(frame: String): Unit = frames.put(frame)

    def close(): Unit = closed.countDown()

    def isClosed: Boolean = closed.getCount == 0

    /** Whether the upstream was told to close within the timeout. */
    def awaitClosed(): Boolean = closed.await(TimeoutMillis, TimeUnit.MILLISECONDS)

    def nextFrame(): String =
      val frame = frames.poll(TimeoutMillis, TimeUnit.MILLISECONDS)
      Option(frame).getOrElse(throw AssertionError("no frame went upstream"))
