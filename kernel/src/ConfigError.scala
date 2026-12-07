package com.worxbend.obsctl.kernel

import java.nio.file.Path

/** Why a configuration file did not load. A `key` is the path of the value, as `listen.port` or `clients[0].name`. */
enum ConfigError:
  case Unreadable(file: Path, reason: String)
  case MalformedYaml(file: Path, reason: String)
  case UnknownKey(key: String)
  case MissingKey(key: String)
  case WrongType(key: String, expected: String)
  case SecretUnavailable(key: String, error: SecretError)
  case InvalidFingerprint(key: String, error: FingerprintError)
  case InvalidValue(reason: String)

  def message: String = this match
    case Unreadable(file, reason)       => s"cannot read $file: $reason"
    case MalformedYaml(file, reason)    => s"$file is not valid YAML: $reason"
    case UnknownKey(key)                => s"unknown key '$key'"
    case MissingKey(key)                => s"missing required key '$key'"
    case WrongType(key, expected)       => s"${ConfigError.describe(key)} must be $expected"
    case SecretUnavailable(key, error)  => s"'$key': ${error.message}"
    case InvalidFingerprint(key, error) => s"'$key': ${error.message}"
    case InvalidValue(reason)           => s"invalid value: $reason"

object ConfigError:
  private def describe(key: String): String = if key.isEmpty then "the document" else s"'$key'"

enum SecretError:
  case FileMissing(file: Path)
  case FileUnreadable(file: Path, reason: String)
  case EnvironmentVariableMissing(name: String)
  case GroupOrOther(file: Path)

  def message: String = this match
    case FileMissing(file)                => s"secret file $file does not exist"
    case FileUnreadable(file, reason)     => s"cannot read secret file $file: $reason"
    case EnvironmentVariableMissing(name) => s"environment variable $name is not set"
    case GroupOrOther(file)               =>
      s"secret file $file must not be readable or writable by group or other"
