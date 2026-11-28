package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.domain.ObsSessionRequest
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, Hello, Identified}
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
