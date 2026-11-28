package com.worxbend.obsctl.testkit

import com.worxbend.obsctl.protocol.obs.DecodeError
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.{JSONArray, JSONBoolean, JSONLong, JSONObject, JSONString, JSONValue}
import wvlet.uni.json.JSONParseException

/** A client frame after Identified: its op code and its `d` object. */
final private[testkit] case class Envelope(op: Long, data: JSONObject)

/** The frames OBS sends after Identified, and the envelope of the frames it reads. Built on Uni's JSON so that the
  * testkit's main sources stay free of the protocol library's types (SPEC 4.7).
  */
private[testkit] object FakeObsWire:
  val EventOp                = 5L
  val RequestOp              = 6L
  val RequestResponseOp      = 7L
  val RequestBatchOp         = 8L
  val RequestBatchResponseOp = 9L

  def parseObject(text: String): Either[DecodeError, JSONObject] =
    try
      JSON.parseAny(text) match
        case message: JSONObject => Right(message)
        case _                   => Left(DecodeError.Malformed)
    catch case _: JSONParseException => Left(DecodeError.Malformed)

  /** A missing or non-integer `op` is `InvalidOpCode`, which OBS closes with 4006 also after Identified. */
  def envelope(text: String): Either[DecodeError, Envelope] =
    for
      message <- parseObject(text = text)
      op      <- message.get("op") match
              case Some(JSONLong(op)) => Right(op)
              case _                  => Left(DecodeError.InvalidOpCode)
      data <- message.get("d") match
                case Some(data: JSONObject) => Right(data)
                case Some(_)                => Left(DecodeError.WrongFieldType(name = "d"))
                case None                   => Left(DecodeError.MissingField(name = "d"))
    yield Envelope(op = op, data = data)

  def requestResponse(requestType: String, requestId: JSONValue, reply: FakeObsReply): String =
    frame(
      op   = RequestResponseOp,
      data = JSONObject(
        Seq("requestType" -> JSONString(requestType), "requestId" -> requestId) ++ outcome(reply = reply)
      ),
    )

  /** One entry of `results`; it carries a `requestId` only when the request in the batch had one. */
  def batchResult(requestType: String, requestId: Option[JSONValue], reply: FakeObsReply): JSONObject =
    JSONObject(
      Seq("requestType" -> JSONString(requestType)) ++ requestId.map("requestId" -> _) ++ outcome(reply = reply)
    )

  def batchResponse(requestId: JSONValue, results: Vector[JSONObject]): String =
    frame(
      op   = RequestBatchResponseOp,
      data = JSONObject(Seq("requestId" -> requestId, "results" -> JSONArray(results))),
    )

  def event(eventType: String, eventIntent: Long, eventData: JSONObject): String =
    frame(
      op   = EventOp,
      data = JSONObject(
        Seq(
          "eventType"   -> JSONString(eventType),
          "eventIntent" -> JSONLong(eventIntent),
          "eventData"   -> eventData,
        )
      ),
    )

  /** OBS leaves out `responseData` when a request has none. */
  private def outcome(reply: FakeObsReply): Seq[(String, JSONValue)] = reply match
    case FakeObsReply.Success(responseData) =>
      Seq("requestStatus" -> status(isSuccess = true, code = FakeObsReply.SuccessCode, comment = None)) ++
        Option.when(!responseData.isEmpty)("responseData" -> responseData)
    case FakeObsReply.Failure(code, comment) =>
      Seq("requestStatus" -> status(isSuccess = false, code = code, comment = Some(comment)))

  private def status(isSuccess: Boolean, code: Int, comment: Option[String]): JSONObject =
    JSONObject(
      Seq("result" -> JSONBoolean(isSuccess), "code" -> JSONLong(code.toLong)) ++
        comment.map(text => "comment" -> JSONString(text))
    )

  private def frame(op: Long, data: JSONObject): String =
    JSONObject(Seq("op" -> JSONLong(op), "d" -> data)).toJSON
