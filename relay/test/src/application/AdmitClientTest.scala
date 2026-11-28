package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.tunnel.ObsStatus
import com.worxbend.obsctl.relay.domain.{AgentPresence, AgentStatus, ClientRefusal, ObsVersions}
import wvlet.uni.test.*

class AdmitClientTest extends UniTest:
  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )

  final private case class FixedPresence(status: AgentStatus) extends AgentPresence

  private def admit(status: AgentStatus): AdmitClient = AdmitClient(presence = FixedPresence(status = status))

  private val online = AgentStatus.Online(obs = obsUp)

  test("a client is admitted with the versions of the agent's last OBS status") {
    admit(status = online)(subprotocols = Seq.empty) shouldBe
      Right(ObsVersions(obsStudioVersion = Some("31.0.2"), obsWebSocketVersion = "5.5.4", rpcVersion = 1))
  }

  test("an OBS that did not report its studio version still fills a Hello") {
    admit(status = AgentStatus.Online(obs = obsUp.copy(obsStudioVersion = None)))(subprotocols = Seq.empty) shouldBe
      Right(ObsVersions(obsStudioVersion = None, obsWebSocketVersion = "5.5.4", rpcVersion = 1))
  }

  test("obswebsocket.json is admitted") {
    admit(status = online)(subprotocols = Seq("obswebsocket.json")).isRight shouldBe true
  }

  test("a request that offers only obswebsocket.msgpack is refused") {
    admit(status = online)(subprotocols = Seq("obswebsocket.msgpack")) shouldBe Left(ClientRefusal.MsgPackRequested)
  }

  test("obswebsocket.msgpack offered together with obswebsocket.json is admitted, in either order (rule 2)") {
    Seq(Seq("obswebsocket.json", "obswebsocket.msgpack"), Seq("obswebsocket.msgpack", "obswebsocket.json")) foreach {
      requested => admit(status = online)(subprotocols = requested).isRight shouldBe true
    }
  }

  test("an offline agent refuses the client") {
    admit(status = AgentStatus.Offline)(subprotocols = Seq.empty) shouldBe Left(ClientRefusal.AgentOffline)
  }

  test("an unreachable OBS, or one without versions, refuses the client") {
    Seq(
      obsUp.copy(reachable           = false),
      obsUp.copy(obsWebSocketVersion = None),
      obsUp.copy(rpcVersion          = None),
    ) foreach { obs =>
      admit(status = AgentStatus.Online(obs = obs))(subprotocols = Seq.empty) shouldBe
        Left(ClientRefusal.ObsUnreachable)
    }
  }
