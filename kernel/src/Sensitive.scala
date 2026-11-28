package com.worxbend.obsctl.kernel

import wvlet.uni.msgpack.spi.{Packer, Unpacker}
import wvlet.uni.weaver.{Weaver, WeaverConfig, WeaverContext}

/** A secret, such as a password. Its value never appears in `toString`, logs, errors or written JSON. */
final class Sensitive[A] private (value: A):
  def reveal: A = value

  override def toString: String = Sensitive.Redacted

object Sensitive:
  val Redacted: String = "Sensitive(<redacted>)"

  def apply[A](value: A): Sensitive[A] = new Sensitive(value)

  /** Reads a secret from text. Writing emits only the redaction marker, so serialising a configuration cannot leak it. */
  given Weaver[Sensitive[String]] = new Weaver[Sensitive[String]]:
    def pack(packer: Packer, secret: Sensitive[String], config: WeaverConfig): Unit =
      Weaver.stringWeaver.pack(p = packer, v = Redacted, config = config)

    def unpack(unpacker: Unpacker, context: WeaverContext): Unit =
      Weaver.stringWeaver.unpack(u = unpacker, context = context)
      if !context.hasError then context.setObject(v = Sensitive(value = context.getString))
