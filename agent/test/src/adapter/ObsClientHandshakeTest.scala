package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.domain.ObsSessionRequest
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, Hello, Identified}
import com.worxbend.obsctl.protocol.tunnel.SessionFailure
import wvlet.uni.test.*

class ObsClientHandshakeTest extends UniTest:
  private val hello =
    Hello(obsStudioVersion = "31.1.2", obsWebSocketVersion = "5.6.3", rpcVersion = 1, authentication = None)

  test("the session returns the rpcVersion OBS negotiated, not the one the client requested") {
    val firstStep = ObsClientHandshake.session(
      request  = ObsSessionRequest(rpcVersion = 1, eventSubscriptions = None),
      password = Sensitive("local-obs-password"),
    )
    firstStep(HandshakeCodec.encodeHello(hello)) match
      case HandshakeStep.Answer(_, next) =>
        next(HandshakeCodec.encodeIdentified(Identified(negotiatedRpcVersion = 3))) shouldBe
          HandshakeStep.Done(value = 3)
      case other => fail(s"expected an Identify answer, got ${other}")
  }

  test("a close before Identified maps to why the session failed") {
    Seq(4009, 1006, 1001, 4010, 1000).map(code => code -> ObsClientHandshake.failureOnClose(code = code)) shouldBe Seq(
      4009 -> SessionFailure.ObsAuthFailed,
      1006 -> SessionFailure.ObsUnreachable,
      1001 -> SessionFailure.ObsUnreachable,
      4010 -> SessionFailure.ObsRejected,
      1000 -> SessionFailure.ObsRejected,
    )
  }
