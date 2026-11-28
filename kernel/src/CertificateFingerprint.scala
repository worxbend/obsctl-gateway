package com.worxbend.obsctl.kernel

import java.util.Locale
import wvlet.uni.msgpack.spi.{Packer, Unpacker}
import wvlet.uni.weaver.{Weaver, WeaverConfig, WeaverContext}

/** SHA-256 over a DER certificate. Its text is always canonical: `sha256:` and 64 lower-case hex digits. */
opaque type CertificateFingerprint = String

object CertificateFingerprint:
  private val Prefix       = "sha256:"
  private val PlainDigest  = "[0-9a-f]{64}".r
  private val PairedDigest = "(?:[0-9a-f]{2}:){31}[0-9a-f]{2}".r

  /** Accepts the canonical text, upper case, and the digest as `:`-separated pairs. */
  def parse(text: String): Either[FingerprintError, CertificateFingerprint] =
    val lowerCase = text.toLowerCase(Locale.ROOT)
    if !lowerCase.startsWith(Prefix) then Left(FingerprintError.MissingPrefix)
    else
      lowerCase.drop(Prefix.length) match
        case digest @ PlainDigest()  => Right(Prefix + digest)
        case digest @ PairedDigest() => Right(Prefix + digest.replace(":", ""))
        case _                       => Left(FingerprintError.MalformedDigest)

  extension (fingerprint: CertificateFingerprint) def canonical: String = fingerprint

  /** Writes the canonical text and reads every form `parse` accepts, so messages and configuration hold the type. */
  given Weaver[CertificateFingerprint] = new Weaver[CertificateFingerprint]:
    def pack(packer: Packer, fingerprint: CertificateFingerprint, config: WeaverConfig): Unit =
      Weaver.stringWeaver.pack(p = packer, v = fingerprint, config = config)

    def unpack(unpacker: Unpacker, context: WeaverContext): Unit =
      Weaver.stringWeaver.unpack(u = unpacker, context = context)
      if !context.hasError then
        parse(text = context.getString) match
          case Right(fingerprint) => context.setObject(v = fingerprint)
          case Left(error)        => context.setError(e = IllegalArgumentException(error.message))
