package com.worxbend.obsctl.relay.domain

/** Why a client upgrade is answered with a status instead of a WebSocket (SPEC 4.2 rule 2). */
enum ClientRefusal:
  case AddressNotAllowed
  case AddressLockedOut
  case MsgPackRequested
  case AgentOffline
  case ObsUnreachable
  case SessionLimit
  case PendingHandshakes

  def message: String = this match
    case AddressNotAllowed => "the address is not allowed"
    case AddressLockedOut  => "the address is locked out"
    case MsgPackRequested  => "it asked only for obswebsocket.msgpack, which the relay does not speak"
    case AgentOffline      => "the agent is offline"
    case ObsUnreachable    => "OBS is unreachable"
    case SessionLimit      => "the session limit is reached"
    case PendingHandshakes => "the pending handshake limit is reached"
