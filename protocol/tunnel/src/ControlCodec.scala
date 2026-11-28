package com.worxbend.obsctl.protocol.tunnel

import scala.annotation.tailrec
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
  /** Deeper than any control message nests (two levels), far below what overflows Weaver's recursive conversion. */
  private val MaxDepth = 32

  // Encoding through the enum's own Weaver keeps the `@type` field; a case's derived Weaver would drop it.
  def encode[A](message: A)(using weaver: Weaver[A]): String = weaver.toJson(v = message)

  // Weaver reports bad input only by throwing: IllegalArgumentException for a wrong shape, MessageException for an
  // integer that does not fit its field. It also decodes a bare string as a case name and `null` as a null value,
  // so only an object reaches it. Its conversion recurses once per level, so a deeply nested frame would overflow the
  // stack; the depth is checked before parsing.
  //
  // Weaver also coerces, and a peer must not rely on it: an integer field takes a numeric string ("1"), a whole
  // float (1.0, 1e2) or a boolean (true is 1); a string field takes a number or a boolean (7 becomes "7"); a boolean
  // field takes a string or a number ("false", "no", "0", "" and 0 are false, anything else true); `@type` and field
  // names match regardless of case and of snake_case, while enum values such as `reason` must match exactly; unknown
  // fields are ignored.
  def decode[A](text: String)(using weaver: Weaver[A]): Either[ControlDecodeError, A] =
    if isNestedTooDeep(text = text, index = 0, depth = 0, isInString = false) then
      Left(ControlDecodeError.Malformed(detail = s"a control message nests at most $MaxDepth levels"))
    else
      try
        JSON.parseAny(text) match
          case json: JSON.JSONObject => Right(weaver.fromJSONValue(v = json))
          case _                     => Left(ControlDecodeError.NotAnObject)
      catch
        case error: JSONParseException       => Left(ControlDecodeError.NotJson(detail = describe(error = error)))
        case error: IllegalArgumentException => Left(ControlDecodeError.Malformed(detail = describe(error = error)))
        case error: MessageException         => Left(ControlDecodeError.Malformed(detail = describe(error = error)))

  /** Counts brackets outside strings. Text that is not JSON passes here and fails in the parser. */
  @tailrec
  private def isNestedTooDeep(text: String, index: Int, depth: Int, isInString: Boolean): Boolean =
    if depth > MaxDepth then true
    else if index >= text.length then false
    else
      val next = index + 1
      text.charAt(index) match
        case '\\' if isInString => isNestedTooDeep(text = text, index = next + 1, depth = depth, isInString = true)
        case '"'                => isNestedTooDeep(text = text, index = next, depth = depth, isInString = !isInString)
        case '{' | '[' if !isInString =>
          isNestedTooDeep(text = text, index = next, depth = depth + 1, isInString = false)
        case '}' | ']' if !isInString =>
          isNestedTooDeep(text = text, index = next, depth = depth - 1, isInString = false)
        case _ => isNestedTooDeep(text = text, index = next, depth = depth, isInString = isInString)

  private def describe(error: Exception): String = Option(error.getMessage).getOrElse(error.getClass.getSimpleName)
