package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.protocol.obs.{DecodeError, ObsCloseCode}

/** Why a client session ends before Identified, each with the close code of SPEC 4.2 rules 4 and 9. */
enum HandshakeError:
  case Undecodable(error: DecodeError)
  case AuthenticationFailed
  case UnsupportedRpcVersion(requested: Int)
  case IdentifyTimedOut
  case AlreadyIdentified
  case SessionUnavailable

  def closeCode: Int = this match
    case Undecodable(error)       => error.closeCode.code
    case AuthenticationFailed     => ObsCloseCode.AuthenticationFailed.code
    case UnsupportedRpcVersion(_) => ObsCloseCode.UnsupportedRpcVersion.code
    case IdentifyTimedOut         => HandshakeError.PolicyViolation
    case AlreadyIdentified        => ObsCloseCode.AlreadyIdentified.code
    case SessionUnavailable       => HandshakeError.InternalError

  /** The close frame's reason. It names fields, never their values, which may hold credentials (SPEC 5, Logging). */
  def reason: String = this match
    case Undecodable(error)               => HandshakeError.describe(error = error)
    case AuthenticationFailed             => "authentication failed"
    case UnsupportedRpcVersion(requested) => s"rpcVersion $requested is not supported"
    case IdentifyTimedOut                 => "no Identify in time"
    case AlreadyIdentified                => "only one Identify is allowed"
    case SessionUnavailable               => "the OBS session could not be opened"

object HandshakeError:
  private val PolicyViolation = 1008
  private val InternalError   = 1011

  private def describe(error: DecodeError): String = error match
    case DecodeError.Malformed            => "the message is not a JSON object"
    case DecodeError.UnexpectedOpCode(op) => s"op $op is not allowed before Identified"
    case DecodeError.MissingField(name)   => s"the field '$name' is missing"
    case DecodeError.WrongFieldType(name) => s"the field '$name' has the wrong type"
    case DecodeError.InvalidOpCode        => "op is missing or not an integer"
