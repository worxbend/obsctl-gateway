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
    encode(
      op     = HelloOp,
      fields = Map(
        "obsStudioVersion"    -> JsonValue.Str(value = hello.obsStudioVersion),
        "obsWebSocketVersion" -> JsonValue.Str(value = hello.obsWebSocketVersion),
        "rpcVersion"          -> number(value = hello.rpcVersion),
      ) ++ authentication,
    )

  def decodeHello(text: String): Either[DecodeError, Hello] =
    for
      fields              <- payload(text = text, expectedOp = HelloOp)
      obsStudioVersion    <- requiredString(value = fields.get("obsStudioVersion"), name = "obsStudioVersion")
      obsWebSocketVersion <- requiredString(value = fields.get("obsWebSocketVersion"), name = "obsWebSocketVersion")
      rpcVersion          <- requiredInt(value = fields.get("rpcVersion"), name = "rpcVersion")
      authentication      <- optionalParameters(value = fields.get("authentication"))
    yield Hello(
      obsStudioVersion    = obsStudioVersion,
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

  private def payload(text: String, expectedOp: Int): Either[DecodeError, Fields] =
    Protocol
      .decode(text = text)
      .left
      .map(_ => DecodeError.Malformed)
      .flatMap: message =>
        Either.cond(message.op == expectedOp, message.data.fields, DecodeError.UnexpectedOpCode(op = message.op))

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
