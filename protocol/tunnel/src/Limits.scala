package com.worxbend.obsctl.protocol.tunnel

import wvlet.uni.msgpack.spi.{Packer, Unpacker}
import wvlet.uni.weaver.{Weaver, WeaverConfig, WeaverContext}

/** The relay's `limits` the agent must follow, sent in `Welcome`: the heartbeat interval (rule 7 of SPEC 4.3), the
  * budget for opening a session, after which the relay has given up on it, and the largest message a data channel
  * carries.
  */
final case class Limits(
  pingIntervalMs:       Int,
  sessionOpenTimeoutMs: Int,
  maxMessageBytes:      Int,
)

object Limits:
  private val fieldWeaver: Weaver[Limits] = Weaver.derived[Limits]

  /** Each limit must be positive (SPEC 4.3); a decoded `Limits` that is not names its first offending field. */
  given Weaver[Limits] = new Weaver[Limits]:
    def pack(packer: Packer, limits: Limits, config: WeaverConfig): Unit =
      fieldWeaver.pack(p = packer, v = limits, config = config)

    def unpack(unpacker: Unpacker, context: WeaverContext): Unit =
      fieldWeaver.unpack(u = unpacker, context = context)
      // A JSON null leaves no error and a null value; the enclosing message's weaver rejects that null field.
      context.getLastValue match
        case limits: Limits if !context.hasError =>
          firstNonPositive(limits = limits).foreach: name =>
            context.setError(e = IllegalArgumentException(s"'$name' in limits must be positive"))
        case _ => ()

  private def firstNonPositive(limits: Limits): Option[String] =
    Seq(
      "pingIntervalMs"       -> limits.pingIntervalMs,
      "sessionOpenTimeoutMs" -> limits.sessionOpenTimeoutMs,
      "maxMessageBytes"      -> limits.maxMessageBytes,
    ).collectFirst { case (name, value) if value <= 0 => name }
