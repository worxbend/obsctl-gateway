package com.worxbend.obsctl.agent.domain

import com.worxbend.obsctl.kernel.ConfigError

/** Why an agent configuration is refused. A `key` is the path of the value in `config.yml`, as `gateway.port`. */
enum AgentConfigError:
  case Unloadable(error: ConfigError)
  case BlankValue(key: String)
  case OutOfRange(key: String, value: Int, range: String)
  case EmptyList(key: String)
  case NotWebSocketUrl(key: String, text: String)

  def message: String = this match
    case Unloadable(error)             => error.message
    case BlankValue(key)               => s"'$key' must not be blank"
    case OutOfRange(key, value, range) => s"'$key' is $value, but must be $range"
    case EmptyList(key)                => s"'$key' must list at least one entry"
    case NotWebSocketUrl(key, text)    => s"'$key': '$text' is not a ws:// URL with a host"
