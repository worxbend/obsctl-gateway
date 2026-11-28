package com.worxbend.obsctl.protocol.obs

import com.worxbend.obs.websocket.client.protocol.{JsonObject, JsonValue, Protocol, WireMessage}
import com.worxbend.obs.websocket.client.protocol.enums.WebSocketOpCode

/** Reads and writes the three handshake messages over the protocol library's `WireMessage`. The library's types stay
  * private here, so a change in the library touches only this object (SPEC 4.7, D10).
  */
object HandshakeCodec:
  private type Fields = Map[String, JsonValue]

  private val HelloOp      = WebSocketOpCode.Hello.value.toInt
  private val IdentifyOp   = WebSocketOpCode.Identify.value.toInt
  private val IdentifiedOp = WebSocketOpCode.Identified.value.toInt

  def encodeHello(hello: Hello): String =
    val authentication = hello.authentication.map: parameters =>
      "authentication" -> JsonObject(
        fields = Map(
          "challenge" -> JsonValue.Str(value = parameters.challenge.text),
          "salt"      -> JsonValue.Str(value = parameters.salt.text),
        )
      )
    val obsStudioVersion = Option
      .when(hello.obsStudioVersion != Hello.UnknownObsStudioVersion)(hello.obsStudioVersion)
      .map(version => "obsStudioVersion" -> JsonValue.Str(value = version))
    encode(
      op     = HelloOp,
      fields = Map(
        "obsWebSocketVersion" -> JsonValue.Str(value = hello.obsWebSocketVersion),
        "rpcVersion"          -> number(value = hello.rpcVersion),
      ) ++ obsStudioVersion ++ authentication,
    )

  def decodeHello(text: String): Either[DecodeError, Hello] =
    for
      fields              <- payload(text = text, expectedOp = HelloOp)
      obsStudioVersion    <- optionalString(value = fields.get("obsStudioVersion"), name = "obsStudioVersion")
      obsWebSocketVersion <- requiredString(value = fields.get("obsWebSocketVersion"), name = "obsWebSocketVersion")
      rpcVersion          <- requiredInt(value = fields.get("rpcVersion"), name = "rpcVersion")
      authentication      <- optionalParameters(value = fields.get("authentication"))
    yield Hello(
      obsStudioVersion    = obsStudioVersion.getOrElse(Hello.UnknownObsStudioVersion),
      obsWebSocketVersion = obsWebSocketVersion,
      rpcVersion          = rpcVersion,
      authentication      = authentication,
    )

  def encodeIdentify(identify: Identify): String =
    encode(
      op     = IdentifyOp,
      fields = Map("rpcVersion" -> number(value = identify.rpcVersion)) ++
        identify.authentication.map(response => "authentication" -> JsonValue.Str(value = response)) ++
        identify.eventSubscriptions.map(mask => "eventSubscriptions" -> number(value = mask)),
    )

  /** `authentication` may be absent, `null` or a string (SPEC 4.2 rule 4). `rpcVersion` is not checked here. */
  def decodeIdentify(text: String): Either[DecodeError, Identify] =
    for
      fields             <- payload(text = text, expectedOp = IdentifyOp)
      rpcVersion         <- requiredInt(value = fields.get("rpcVersion"), name = "rpcVersion")
      authentication     <- nullableString(value = fields.get("authentication"), name = "authentication")
      eventSubscriptions <- optionalLong(value = fields.get("eventSubscriptions"), name = "eventSubscriptions")
    yield Identify(rpcVersion = rpcVersion, authentication = authentication, eventSubscriptions = eventSubscriptions)

  def encodeIdentified(identified: Identified): String =
    encode(op = IdentifiedOp, fields = Map("negotiatedRpcVersion" -> number(value = identified.negotiatedRpcVersion)))

  def decodeIdentified(text: String): Either[DecodeError, Identified] =
    for
      fields     <- payload(text = text, expectedOp = IdentifiedOp)
      negotiated <- requiredInt(value = fields.get("negotiatedRpcVersion"), name = "negotiatedRpcVersion")
    yield Identified(negotiatedRpcVersion = negotiated)

  private def encode(op: Int, fields: Fields): String =
    Protocol.encode(WireMessage(op = op, data = JsonObject(fields = fields)))

  private def number(value: Long): JsonValue = JsonValue.Num(value = BigDecimal(value))

  /** Checks the frame in the order OBS does, so each fault closes with OBS's code: the object, then `op`, then whether
    * that `op` is allowed, and only then `d` (SPEC 4.2 rule 4).
    */
  private def payload(text: String, expectedOp: Int): Either[DecodeError, Fields] =
    for
      frame <- frameFields(text = text)
      op    <- opCode(value = frame.get("op"))
      _     <- Either.cond(op == expectedOp, (), DecodeError.UnexpectedOpCode(op = op))
      data  <- dataFields(value = frame.get("d"))
    yield data

  private def frameFields(text: String): Either[DecodeError, Fields] =
    JsonValue.parse(text = text) match
      case Right(frame: JsonObject) => Right(frame.fields)
      case Right(_) | Left(_)       => Left(DecodeError.Malformed)

  private def opCode(value: Option[JsonValue]): Either[DecodeError, Int] =
    value match
      case Some(JsonValue.Num(op)) if op.isValidInt => Right(op.toInt)
      case _                                        => Left(DecodeError.InvalidOpCode)

  // OBS reads an absent `d` as null and closes both with the missing-field code.
  private def dataFields(value: Option[JsonValue]): Either[DecodeError, Fields] =
    value match
      case Some(data: JsonObject)      => Right(data.fields)
      case None | Some(JsonValue.Null) => Left(DecodeError.MissingField(name = "d"))
      case Some(_)                     => Left(DecodeError.WrongFieldType(name = "d"))

  private def optionalParameters(value: Option[JsonValue]): Either[DecodeError, Option[AuthenticationParameters]] =
    value match
      case None                     => Right(None)
      case Some(nested: JsonObject) => parameters(fields = nested.fields).map(Some(_))
      case Some(_)                  => Left(DecodeError.WrongFieldType(name = "authentication"))

  private def parameters(fields: Fields): Either[DecodeError, AuthenticationParameters] =
    for
      challenge <- requiredString(value = fields.get("challenge"), name = "authentication.challenge")
      salt      <- requiredString(value = fields.get("salt"), name = "authentication.salt")
    yield AuthenticationParameters(challenge = Challenge(challenge), salt = Salt(salt))

  private def requiredString(value: Option[JsonValue], name: String): Either[DecodeError, String] =
    value match
      case None                       => Left(DecodeError.MissingField(name = name))
      case Some(JsonValue.Str(found)) => Right(found)
      case Some(_)                    => Left(DecodeError.WrongFieldType(name = name))

  private def optionalString(value: Option[JsonValue], name: String): Either[DecodeError, Option[String]] =
    value match
      case None                       => Right(None)
      case Some(JsonValue.Str(found)) => Right(Some(found))
      case Some(_)                    => Left(DecodeError.WrongFieldType(name = name))

  private def nullableString(value: Option[JsonValue], name: String): Either[DecodeError, Option[String]] =
    value match
      case None | Some(JsonValue.Null) => Right(None)
      case Some(JsonValue.Str(found))  => Right(Some(found))
      case Some(_)                     => Left(DecodeError.WrongFieldType(name = name))

  private def requiredInt(value: Option[JsonValue], name: String): Either[DecodeError, Int] =
    value match
      case None                                           => Left(DecodeError.MissingField(name = name))
      case Some(JsonValue.Num(found)) if found.isValidInt => Right(found.toInt)
      case Some(_)                                        => Left(DecodeError.WrongFieldType(name = name))

  private def optionalLong(value: Option[JsonValue], name: String): Either[DecodeError, Option[Long]] =
    value match
      case None                                            => Right(None)
      case Some(JsonValue.Num(found)) if found.isValidLong => Right(Some(found.toLong))
      case Some(_)                                         => Left(DecodeError.WrongFieldType(name = name))
