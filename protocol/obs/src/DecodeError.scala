package com.worxbend.obsctl.protocol.obs

/** Why a handshake frame could not be read. Names fields only, never their values, which may hold credentials. */
enum DecodeError:
  /** Not JSON, or without an integer `op` and an object `d`. */
  case Malformed
  case UnexpectedOpCode(op: Int)
  case MissingField(name: String)
  case WrongFieldType(name: String)

  /** The code a server closes with when a client's frame before Identified fails this way (SPEC 4.2 rule 4). */
  def closeCode: ObsCloseCode = this match
    case Malformed           => ObsCloseCode.MessageDecodeError
    case UnexpectedOpCode(_) => ObsCloseCode.NotIdentified
    case MissingField(_)     => ObsCloseCode.MissingDataField
    case WrongFieldType(_)   => ObsCloseCode.InvalidDataFieldType
