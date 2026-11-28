package com.worxbend.obsctl.kernel

enum FingerprintError:
  case MissingPrefix
  case MalformedDigest

  def message: String = this match
    case MissingPrefix   => "a certificate fingerprint starts with sha256:"
    case MalformedDigest => "a certificate fingerprint has 64 hex digits after sha256:, optionally as pairs joined by :"
