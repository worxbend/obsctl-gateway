package com.worxbend.obsctl.protocol.obs

import com.worxbend.obs.websocket.client.protocol.enums.WebSocketCloseCode
import wvlet.uni.test.*

class ObsCloseCodeTest extends UniTest:
  test("every code equals the protocol library's constant of the same name") {
    val library = Map(
      ObsCloseCode.MessageDecodeError    -> WebSocketCloseCode.MessageDecodeError,
      ObsCloseCode.MissingDataField      -> WebSocketCloseCode.MissingDataField,
      ObsCloseCode.InvalidDataFieldType  -> WebSocketCloseCode.InvalidDataFieldType,
      ObsCloseCode.UnknownOpCode         -> WebSocketCloseCode.UnknownOpCode,
      ObsCloseCode.NotIdentified         -> WebSocketCloseCode.NotIdentified,
      ObsCloseCode.AlreadyIdentified     -> WebSocketCloseCode.AlreadyIdentified,
      ObsCloseCode.AuthenticationFailed  -> WebSocketCloseCode.AuthenticationFailed,
      ObsCloseCode.UnsupportedRpcVersion -> WebSocketCloseCode.UnsupportedRpcVersion,
      ObsCloseCode.SessionInvalidated    -> WebSocketCloseCode.SessionInvalidated,
    )
    library.keySet shouldBe ObsCloseCode.values.toSet
    library.filter((code, constant) => code.code.toLong != constant.value) shouldBe Map.empty
  }

  test("each decode error maps to its close code") {
    List(
      DecodeError.Malformed,
      DecodeError.UnexpectedOpCode(op = 6),
      DecodeError.MissingField(name   = "rpcVersion"),
      DecodeError.WrongFieldType(name = "rpcVersion"),
      DecodeError.InvalidOpCode,
    ).map(_.closeCode.code) shouldBe List(4002, 4007, 4003, 4004, 4006)
  }
