package com.worxbend.obsctl.agent.adapter

import java.util.concurrent.atomic.AtomicLong
import scala.annotation.tailrec
import scala.util.control.NonFatal
import wvlet.uni.http.WebSocketContext

/** Uni's client does not report how much `send` has queued, and `send` itself never blocks (F19). The counter is the
  * client's private `pendingBytes`.
  */
object ClientQueue:
  def queuedBytes(socket: WebSocketContext): Long =
    // A missing counter is treated as empty so a Uni rename does not take the agent offline. Uni still aborts at 16 MiB.
    pending(cls = socket.getClass).flatMap(field => read(target = socket, field = field)).getOrElse(0L)

  private def read(target: AnyRef, field: java.lang.reflect.Field): Option[Long] =
    try
      field.setAccessible(true)
      field.get(target) match
        case pending: AtomicLong => Some(pending.get())
        case _                   => None
    catch case NonFatal(_) => None

  @tailrec
  private def pending(cls: Class[?]): Option[java.lang.reflect.Field] =
    if cls == classOf[Object] then None
    else
      cls.getDeclaredFields.find(_.getName == "pendingBytes") match
        case found @ Some(_) => found
        case None            => pending(cls = cls.getSuperclass)
