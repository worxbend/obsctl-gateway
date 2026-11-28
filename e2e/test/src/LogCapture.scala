package com.worxbend.obsctl.e2e

import java.io.{PrintWriter, StringWriter}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.{Handler, Level, Logger, LogRecord}
import scala.jdk.CollectionConverters.*

/** Every record logged anywhere in the JVM while `during` runs: Uni's loggers are `java.util.logging` loggers that
  * pass their records up to the root logger, where this handler listens. Each line holds the logger name, the message,
  * its parameters and the stack trace of its cause, so a secret in any of them is seen.
  */
object LogCapture:
  def during[A](body: => A): (A, Vector[String]) =
    val handler = CollectingHandler()
    val root    = Logger.getLogger("")
    root.addHandler(handler)
    try
      val result = body
      (result, handler.lines)
    finally root.removeHandler(handler)

  final private class CollectingHandler extends Handler:
    private val collected = ConcurrentLinkedQueue[String]()

    setLevel(Level.ALL)

    def lines: Vector[String] = collected.asScala.toVector

    override def publish(record: LogRecord): Unit =
      val parameters = Option(record.getParameters).fold("")(_.mkString(" ", " ", ""))
      collected.add(s"${record.getLoggerName} ${record.getMessage}$parameters${trace(record = record)}"): Unit

    override def flush(): Unit = ()

    override def close(): Unit = ()

    private def trace(record: LogRecord): String =
      Option(record.getThrown).fold("") { thrown =>
        val text = StringWriter()
        thrown.printStackTrace(PrintWriter(text))
        s" $text"
      }
