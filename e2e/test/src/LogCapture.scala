package com.worxbend.obsctl.e2e

import java.io.{PrintWriter, StringWriter}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.{Handler, Level, Logger as JulLogger, LogRecord}
import scala.jdk.CollectionConverters.*
import wvlet.uni.log.Logger as UniLogger

/** Every record logged anywhere in the JVM while `during` runs: Uni's loggers are `java.util.logging` loggers that
  * pass their records up to the root logger, where this handler listens. Each line holds the logger name, the message,
  * its parameters and the stack trace of its cause, so a secret in any of them is seen.
  *
  * The first touch of Uni's logger replaces the root handlers. Attach only after that, or the first stack's lines are
  * dropped.
  */
object LogCapture:
  def attach(handler: Handler): Unit =
    val _    = UniLogger.rootLogger
    val root = JulLogger.getLogger("")
    root.addHandler(handler)

  def during[A](body: => A): (A, Vector[String]) =
    val handler = CollectingHandler()
    val root    = JulLogger.getLogger("")
    attach(handler)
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
