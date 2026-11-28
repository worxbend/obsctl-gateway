package com.worxbend.obsctl.protocol.obs

/** The obs-websocket close codes this gateway sends or relies on, with their protocol meaning. */
enum ObsCloseCode(val code: Int):
  case MessageDecodeError    extends ObsCloseCode(4002)
  case MissingDataField      extends ObsCloseCode(4003)
  case InvalidDataFieldType  extends ObsCloseCode(4004)
  case UnknownOpCode         extends ObsCloseCode(4006)
  case NotIdentified         extends ObsCloseCode(4007)
  case AlreadyIdentified     extends ObsCloseCode(4008)
  case AuthenticationFailed  extends ObsCloseCode(4009)
  case UnsupportedRpcVersion extends ObsCloseCode(4010)
  case SessionInvalidated    extends ObsCloseCode(4011)
