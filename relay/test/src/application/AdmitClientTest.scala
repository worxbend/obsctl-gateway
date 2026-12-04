package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.tunnel.ObsStatus
import com.worxbend.obsctl.relay.domain.{
  AgentPresence,
  AgentStatus,
  ClientRefusal,
  ObsVersions,
  SessionCapacity,
  SessionPermit,
}
import java.util.concurrent.atomic.AtomicInteger
import wvlet.uni.test.*

class AdmitClientTest extends UniTest:
  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )

  final private case class FixedPresence(status: AgentStatus) extends AgentPresence

  final private class CountingCapacity extends SessionCapacity:
    private val reserved = AtomicInteger(0)

    def reservations: Int = reserved.get()

    def tryReserve(): Either[ClientRefusal, SessionPermit] =
      reserved.incrementAndGet(): Unit
      Right(CountingCapacity.Permit)

  private object CountingCapacity:
    private object Permit extends SessionPermit:
      def adopt(): Unit      = ()
      def identified(): Unit = ()
      def release(): Unit    = ()

  /** The versions Hello would carry, and how many slots the decision took. A refusal takes none. */
  private def decide(status: AgentStatus, subprotocols: Seq[String]): (Either[ClientRefusal, ObsVersions], Int) =
    val capacity = CountingCapacity()
    val result   = AdmitClient(presence = FixedPresence(status = status), capacity = capacity)(
      subprotocols = subprotocols
    )
    (result.map(_.versions), capacity.reservations)

  private val online = AgentStatus.Online(obs = obsUp)

  test("a client is admitted with the versions of the agent's last OBS status") {
    decide(status = online, subprotocols = Seq.empty) shouldBe
      (Right(ObsVersions(obsStudioVersion = Some("31.0.2"), obsWebSocketVersion = "5.5.4", rpcVersion = 1)), 1)
  }

  test("an OBS that did not report its studio version still fills a Hello") {
    decide(status = AgentStatus.Online(obs = obsUp.copy(obsStudioVersion = None)), subprotocols = Seq.empty) shouldBe
      (Right(ObsVersions(obsStudioVersion = None, obsWebSocketVersion = "5.5.4", rpcVersion = 1)), 1)
  }

  test("obswebsocket.json is admitted") {
    decide(status = online, subprotocols = Seq("obswebsocket.json"))._1.isRight shouldBe true
  }

  test("a request that offers only obswebsocket.msgpack is refused") {
    decide(status = online, subprotocols = Seq("obswebsocket.msgpack")) shouldBe
      (Left(ClientRefusal.MsgPackRequested), 0)
  }

  test("obswebsocket.msgpack offered together with obswebsocket.json is admitted, in either order (rule 2)") {
    Seq(Seq("obswebsocket.json", "obswebsocket.msgpack"), Seq("obswebsocket.msgpack", "obswebsocket.json")) foreach {
      requested => decide(status = online, subprotocols = requested)._1.isRight shouldBe true
    }
  }

  test("an offline agent refuses the client") {
    decide(status = AgentStatus.Offline, subprotocols = Seq.empty) shouldBe (Left(ClientRefusal.AgentOffline), 0)
  }

  test("an unreachable OBS, or one without versions, refuses the client") {
    Seq(
      obsUp.copy(reachable           = false),
      obsUp.copy(obsWebSocketVersion = None),
      obsUp.copy(rpcVersion          = None),
    ) foreach { obs =>
      decide(status = AgentStatus.Online(obs = obs), subprotocols = Seq.empty) shouldBe
        (Left(ClientRefusal.ObsUnreachable), 0)
    }
  }
