package com.worxbend.obsctl.testkit

import wvlet.uni.json.JSON.{JSONArray, JSONLong, JSONObject, JSONString}

/** The outcome of one request, as OBS reports it in `requestStatus` and `responseData`. */
enum FakeObsReply:
  case Success(responseData: JSONObject)
  case Failure(code: Int, comment: String)

  def isSuccess: Boolean = this match
    case Success(_)    => true
    case Failure(_, _) => false

object FakeObsReply:
  /** obs-websocket `RequestStatus` codes. */
  val SuccessCode            = 100
  val MissingRequestTypeCode = 203
  val UnknownRequestTypeCode = 204

  private val SupportedImageFormats = Vector("bmp", "jpeg", "jpg", "png", "webp")

  /** A success whose `responseData` is the given JSON object text; anything else is a mistake in the test. */
  def success(responseData: String): FakeObsReply =
    FakeObsWire
      .parseObject(text = responseData)
      .fold(
        _ => throw IllegalArgumentException("responseData must be a JSON object"),
        data => Success(responseData = data),
      )

  /** What OBS answers to `requestType`; `None` is a request without one. */
  private[testkit] def to(requestType: Option[String], settings: FakeObsSettings): FakeObsReply =
    requestType match
      case None => Failure(code = MissingRequestTypeCode, comment = "Your request is missing a `requestType`")
      case Some("GetVersion")   => version(settings = settings)
      case Some(knownOrUnknown) =>
        settings.replies.getOrElse(
          knownOrUnknown,
          Failure(code = UnknownRequestTypeCode, comment = "Your request type is not valid."),
        )

  /** All seven fields real OBS sends; clients gate on the versions and on `availableRequests` (F3). */
  private def version(settings: FakeObsSettings): FakeObsReply =
    val available = ("GetVersion" +: settings.replies.keys.toVector.sorted).distinct
    Success(responseData =
      JSONObject(
        Seq(
          "obsVersion"            -> JSONString(settings.obsStudioVersion),
          "obsWebSocketVersion"   -> JSONString(settings.obsWebSocketVersion),
          "rpcVersion"            -> JSONLong(1L),
          "availableRequests"     -> strings(values = available),
          "supportedImageFormats" -> strings(values = SupportedImageFormats),
          "platform"              -> JSONString("ubuntu"),
          "platformDescription"   -> JSONString("Ubuntu 24.04.3 LTS"),
        )
      )
    )

  private def strings(values: Vector[String]): JSONArray = JSONArray(values.map(JSONString(_)))
