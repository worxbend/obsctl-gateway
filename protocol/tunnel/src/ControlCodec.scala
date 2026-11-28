package com.worxbend.obsctl.protocol.tunnel

import wvlet.uni.json.{JSON, JSONParseException}
import wvlet.uni.msgpack.spi.MessageException
import wvlet.uni.weaver.Weaver

/** Why a control message could not be read. */
enum ControlDecodeError:
  case NotJson(detail: String)
  case NotAnObject

  /** `detail` comes from the decoder and names the offending type or field. */
  case Malformed(detail: String)

  def message: String = this match
    case NotJson(detail)   => s"not JSON: $detail"
    case NotAnObject       => "a control message is a JSON object"
    case Malformed(detail) => detail

private[tunnel] object ControlCodec:
  // Encoding through the enum's own Weaver keeps the `@type` field; a case's derived Weaver would drop it.
  def encode[A](message: A)(using weaver: Weaver[A]): String = weaver.toJson(v = message)

  // Weaver reports bad input only by throwing: IllegalArgumentException for a wrong shape, MessageException for an
  // integer that does not fit its field. It also decodes a bare string as a case name and `null` as a null value,
  // so only an object reaches it.
  def decode[A](text: String)(using weaver: Weaver[A]): Either[ControlDecodeError, A] =
    try
      JSON.parseAny(text) match
        case json: JSON.JSONObject => Right(weaver.fromJSONValue(v = json))
        case _                     => Left(ControlDecodeError.NotAnObject)
    catch
      case error: JSONParseException       => Left(ControlDecodeError.NotJson(detail = describe(error = error)))
      case error: IllegalArgumentException => Left(ControlDecodeError.Malformed(detail = describe(error = error)))
      case error: MessageException         => Left(ControlDecodeError.Malformed(detail = describe(error = error)))

  private def describe(error: Exception): String = Option(error.getMessage).getOrElse(error.getClass.getSimpleName)
