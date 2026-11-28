package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.kernel.{CertificateFingerprint, ConfigError}

/** Why a relay configuration is refused. A `key` is the path of the value in `relay.yml`, as `limits.max_sessions`. */
enum RelayConfigError:
  case Unloadable(error: ConfigError)
  case PasswordTooShort(minimumLength: Int)
  case FingerprintWithSeveralRoles(fingerprint: CertificateFingerprint, holders: Seq[CertificateHolder])
  case DuplicateClientName(name: String)
  case InvalidAddressBlock(key: String, text: String)
  case OutOfRange(key: String, value: Int, range: String)
  case BlankValue(key: String)

  // Never shows the password, nor how long it is.
  def message: String = this match
    case Unloadable(error)               => error.message
    case PasswordTooShort(minimumLength) =>
      s"'password_file': the password must have at least $minimumLength characters"
    case FingerprintWithSeveralRoles(fingerprint, holders) =>
      s"${fingerprint.canonical} is registered for ${holders.map(_.description).mkString(" and ")}; " +
        "a fingerprint has exactly one role"
    case DuplicateClientName(name)      => s"the client name '$name' is used more than once"
    case InvalidAddressBlock(key, text) =>
      s"'$key': '$text' is not an address block such as 192.0.2.0/24, with no bits set past the prefix"
    case OutOfRange(key, value, range) => s"'$key' is $value, but must be $range"
    case BlankValue(key)               => s"'$key' must not be blank"
