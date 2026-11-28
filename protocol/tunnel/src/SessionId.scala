package com.worxbend.obsctl.protocol.tunnel

import java.security.SecureRandom
import java.util.HexFormat
import wvlet.uni.msgpack.spi.{Packer, Unpacker}
import wvlet.uni.weaver.{Weaver, WeaverConfig, WeaverContext}

/** 128 random bits, written as 32 lower-case hex digits in `OpenSession` and in the session header. */
opaque type SessionId = String

object SessionId:
  private val ByteCount = 16
  private val Text      = "[0-9a-f]{32}".r

  def generate(random: SecureRandom): SessionId =
    val bytes = new Array[Byte](ByteCount)
    random.nextBytes(bytes)
    HexFormat.of().formatHex(bytes)

  /** Accepts only the exact form `generate` writes; the value arrives from the network. */
  def parse(text: String): Option[SessionId] = text match
    case Text() => Some(text)
    case _      => None

  extension (sessionId: SessionId) def text: String = sessionId

  given Weaver[SessionId] = new Weaver[SessionId]:
    def pack(packer: Packer, sessionId: SessionId, config: WeaverConfig): Unit =
      Weaver.stringWeaver.pack(p = packer, v = sessionId, config = config)

    def unpack(unpacker: Unpacker, context: WeaverContext): Unit =
      Weaver.stringWeaver.unpack(u = unpacker, context = context)
      if !context.hasError then
        parse(text = context.getString) match
          case Some(sessionId) => context.setObject(v = sessionId)
          case None => context.setError(e = IllegalArgumentException("a session id is 32 lower-case hex digits"))
