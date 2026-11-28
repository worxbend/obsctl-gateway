package com.worxbend.obsctl.protocol.obs

import wvlet.uni.test.*

class HandshakeCodecTest extends UniTest:
  private val parameters = AuthenticationParameters(
    challenge = Challenge("+IxH4CnCiqpX1rM9scsNynZzbOe4KhDeYcTNS3PDaeY="),
    salt      = Salt("lM1GncleQOaCu9lT1yeUZhFYnqhsLLP1G5lAGo3ixaI="),
  )
  private val hello = Hello(
    obsStudioVersion    = "31.1.2",
    obsWebSocketVersion = "5.6.3",
    rpcVersion          = 1,
    authentication      = Some(parameters),
  )

  private def identifyCloseCode(text: String): Either[ObsCloseCode, Identify] =
    HandshakeCodec.decodeIdentify(text).left.map(_.closeCode)

  test("Hello with authentication round-trips") {
    HandshakeCodec.decodeHello(HandshakeCodec.encodeHello(hello)) shouldBe Right(hello)
  }

  test("Hello without authentication round-trips and has no authentication key") {
    val open = hello.copy(authentication = None)
    HandshakeCodec.encodeHello(open) shouldNotContain "authentication"
    HandshakeCodec.decodeHello(HandshakeCodec.encodeHello(open)) shouldBe Right(open)
  }

  test("OBS's Hello from the protocol document decodes") {
    val text =
      """{"op":0,"d":{"obsStudioVersion":"30.2.0","obsWebSocketVersion":"5.5.0","rpcVersion":1,
        |"authentication":{"challenge":"+IxH4CnCiqpX1rM9scsNynZzbOe4KhDeYcTNS3PDaeY=",
        |"salt":"lM1GncleQOaCu9lT1yeUZhFYnqhsLLP1G5lAGo3ixaI="}}}""".stripMargin
    HandshakeCodec.decodeHello(text) shouldBe
      Right(hello.copy(obsStudioVersion = "30.2.0", obsWebSocketVersion = "5.5.0"))
  }

  test("Hello without obsStudioVersion decodes with an empty one") {
    HandshakeCodec.decodeHello("""{"op":0,"d":{"obsWebSocketVersion":"5.5.0","rpcVersion":1}}""") shouldBe
      Right(Hello(obsStudioVersion = "", obsWebSocketVersion = "5.5.0", rpcVersion = 1, authentication = None))
  }

  test("Hello with an empty obsStudioVersion is written without it and round-trips") {
    val unknownStudio = hello.copy(obsStudioVersion = "")
    HandshakeCodec.encodeHello(unknownStudio) shouldNotContain "obsStudioVersion"
    HandshakeCodec.decodeHello(HandshakeCodec.encodeHello(unknownStudio)) shouldBe Right(unknownStudio)
  }

  test("Hello whose obsStudioVersion is not a string is a wrong field type") {
    HandshakeCodec.decodeHello(
      """{"op":0,"d":{"obsStudioVersion":30,"obsWebSocketVersion":"5.5.0","rpcVersion":1}}"""
    ) shouldBe Left(DecodeError.WrongFieldType(name = "obsStudioVersion"))
  }

  test("a Hello frame without d is a missing field naming d") {
    HandshakeCodec.decodeHello("""{"op":0}""") shouldBe Left(DecodeError.MissingField(name = "d"))
  }

  test("Hello whose authentication is not an object is a wrong field type") {
    HandshakeCodec.decodeHello(
      """{"op":0,"d":{"obsStudioVersion":"30.2.0","obsWebSocketVersion":"5.5.0","rpcVersion":1,"authentication":"x"}}"""
    ) shouldBe Left(DecodeError.WrongFieldType(name = "authentication"))
  }

  test("Hello whose authentication lacks the salt names the nested field") {
    HandshakeCodec.decodeHello(
      """{"op":0,"d":{"obsStudioVersion":"30.2.0","obsWebSocketVersion":"5.5.0","rpcVersion":1,
        |"authentication":{"challenge":"abc"}}}""".stripMargin
    ) shouldBe Left(DecodeError.MissingField(name = "authentication.salt"))
  }

  test("an Identified frame is not a Hello") {
    HandshakeCodec.decodeHello("""{"op":2,"d":{"negotiatedRpcVersion":1}}""") shouldBe
      Left(DecodeError.UnexpectedOpCode(op = 2))
  }

  test("Identify with every field round-trips") {
    val identify = Identify(rpcVersion = 1, authentication = Some("abc="), eventSubscriptions = Some(65615L))
    HandshakeCodec.decodeIdentify(HandshakeCodec.encodeIdentify(identify)) shouldBe Right(identify)
  }

  test("Identify without optional fields is written without them") {
    HandshakeCodec.encodeIdentify(Identify(rpcVersion = 1, authentication = None, eventSubscriptions = None)) shouldBe
      """{"d":{"rpcVersion":1},"op":1}"""
  }

  test("Identify keeps an eventSubscriptions mask beyond 32 bits") {
    HandshakeCodec.decodeIdentify("""{"op":1,"d":{"rpcVersion":1,"eventSubscriptions":8589934591}}""") shouldBe
      Right(Identify(rpcVersion = 1, authentication = None, eventSubscriptions = Some(8589934591L)))
  }

  test("Identify with a null authentication has none") {
    HandshakeCodec.decodeIdentify("""{"op":1,"d":{"rpcVersion":1,"authentication":null}}""") shouldBe
      Right(Identify(rpcVersion = 1, authentication = None, eventSubscriptions = None))
  }

  test("Identify keeps an rpcVersion other than 1, which the server rejects with UnsupportedRpcVersion") {
    HandshakeCodec.decodeIdentify("""{"op":1,"d":{"rpcVersion":2}}""").map(_.rpcVersion) shouldBe Right(2)
  }

  test("printing an Identify shows no authentication value") {
    val identify = Identify(
      rpcVersion         = 1,
      authentication     = Some("1Ct943GAT+6YQUUX47Ia/ncufilbe6+oD6lY+5kaCu4="),
      eventSubscriptions = Some(65615L),
    )
    identify.toString shouldNotContain "1Ct943GAT"
    s"$identify" shouldNotContain "1Ct943GAT"
  }

  test("printing an Identify still shows its other fields and whether authentication is present") {
    Identify(rpcVersion = 1, authentication = Some("abc="), eventSubscriptions = Some(65615L)).toString shouldBe
      "Identify(1,Some(<redacted>),Some(65615))"
    Identify(rpcVersion = 1, authentication = None, eventSubscriptions = None).toString shouldBe
      "Identify(1,None,None)"
  }

  test("Identified round-trips") {
    HandshakeCodec.decodeIdentified(HandshakeCodec.encodeIdentified(Identified(negotiatedRpcVersion = 1))) shouldBe
      Right(Identified(negotiatedRpcVersion = 1))
  }

  test("Identified is written as OBS writes it") {
    HandshakeCodec.encodeIdentified(Identified(negotiatedRpcVersion = 1)) shouldBe
      """{"d":{"negotiatedRpcVersion":1},"op":2}"""
  }

  test("Identified without negotiatedRpcVersion is a missing field") {
    HandshakeCodec.decodeIdentified("""{"op":2,"d":{}}""") shouldBe
      Left(DecodeError.MissingField(name = "negotiatedRpcVersion"))
  }

  // SPEC 4.2 rule 4: each malformed Identify and the close code it maps to.
  final private case class Malformed(description: String, text: String, closeCode: ObsCloseCode)

  private val malformedIdentify = List(
    Malformed("text that is not JSON", "not json", ObsCloseCode.MessageDecodeError),
    Malformed("JSON that is not an object", "[1,2]", ObsCloseCode.MessageDecodeError),
    Malformed("a frame without op", """{"d":{"rpcVersion":1}}""", ObsCloseCode.UnknownOpCode),
    Malformed("an op that is not a number", """{"op":"1","d":{"rpcVersion":1}}""", ObsCloseCode.UnknownOpCode),
    Malformed("an op that is null", """{"op":null,"d":{"rpcVersion":1}}""", ObsCloseCode.UnknownOpCode),
    Malformed("an op that is a fraction", """{"op":1.5,"d":{"rpcVersion":1}}""", ObsCloseCode.UnknownOpCode),
    Malformed("a frame without d", """{"op":1}""", ObsCloseCode.MissingDataField),
    Malformed("a d that is null", """{"op":1,"d":null}""", ObsCloseCode.MissingDataField),
    Malformed("a d that is not an object", """{"op":1,"d":[]}""", ObsCloseCode.InvalidDataFieldType),
    Malformed("a d that is a string", """{"op":1,"d":"x"}""", ObsCloseCode.InvalidDataFieldType),
    Malformed("a Request without d before Identify", """{"op":6}""", ObsCloseCode.NotIdentified),
    Malformed(
      "JSON nested deeper than the parser allows",
      s"""{"op":1,"d":{"rpcVersion":1,"x":${"[" * 100000}${"]" * 100000}}}""",
      ObsCloseCode.MessageDecodeError,
    ),
    Malformed("a Request before Identify", """{"op":6,"d":{"requestType":"GetVersion"}}""", ObsCloseCode.NotIdentified),
    Malformed("a Reidentify before Identify", """{"op":3,"d":{}}""", ObsCloseCode.NotIdentified),
    Malformed("a missing rpcVersion", """{"op":1,"d":{"authentication":"abc="}}""", ObsCloseCode.MissingDataField),
    Malformed(
      "an rpcVersion that is a string",
      """{"op":1,"d":{"rpcVersion":"1"}}""",
      ObsCloseCode.InvalidDataFieldType,
    ),
    Malformed(
      "an rpcVersion that is a fraction",
      """{"op":1,"d":{"rpcVersion":1.5}}""",
      ObsCloseCode.InvalidDataFieldType,
    ),
    Malformed("an rpcVersion that is null", """{"op":1,"d":{"rpcVersion":null}}""", ObsCloseCode.InvalidDataFieldType),
    Malformed(
      "an authentication that is a number",
      """{"op":1,"d":{"rpcVersion":1,"authentication":5}}""",
      ObsCloseCode.InvalidDataFieldType,
    ),
    Malformed(
      "an eventSubscriptions that is a string",
      """{"op":1,"d":{"rpcVersion":1,"eventSubscriptions":"x"}}""",
      ObsCloseCode.InvalidDataFieldType,
    ),
    Malformed(
      "an eventSubscriptions that is null",
      """{"op":1,"d":{"rpcVersion":1,"eventSubscriptions":null}}""",
      ObsCloseCode.InvalidDataFieldType,
    ),
  )

  malformedIdentify.foreach: malformed =>
    test(s"${malformed.description} closes with ${malformed.closeCode.code}") {
      identifyCloseCode(malformed.text) shouldBe Left(malformed.closeCode)
    }
