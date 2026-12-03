package com.worxbend.obsctl.agent.domain

/** How much the agent will queue toward the relay or OBS. Uni's client `send` never blocks: it queues up to 16 MiB and
  * then aborts the socket with 1013 (F19). This bound sits under that, with room for one relay-maximum frame.
  */
object OutboundBound:
  val MaxQueuedBytes: Long = 8L * 1024 * 1024

  /** The close reason. The JDK client cannot send 1013, so the socket uses 1001 and this text. */
  val FullReason: String = "send buffer full"

  def exceeds(queuedBytes: Long, frame: String): Boolean =
    queuedBytes + byteLength(frame = frame) > MaxQueuedBytes

  /** UTF-8 size, over-counting a surrogate pair by two bytes. An over-count closes early, still under Uni's limit. */
  def byteLength(frame: String): Long =
    var bytes = 0L
    var index = 0
    while index < frame.length do
      val code = frame.charAt(index)
      bytes += (if code < 0x80 then 1L else if code < 0x800 then 2L else 3L)
      index += 1
    bytes
