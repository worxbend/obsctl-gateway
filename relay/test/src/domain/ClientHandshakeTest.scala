package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{
  AuthenticationParameters,
  Challenge,
  HandshakeCodec,
  Hello,
  Identified,
  IdentifyFixture,
  ObsAuthentication,
  PasswordVerifier,
  Salt,
}
import com.worxbend.obsctl.relay.RelayConfigFixture.Password
import java.security.SecureRandom
import wvlet.uni.test.*

class ClientHandshakeTest extends UniTest:
  import HandshakeAction.{Close, EndUpstream, Forward, Open, Send}
  import HandshakeEvent.{Disconnected, IdentifyTimeout, OpenFailed, Received, ReceivedBinary, UpstreamReady}

  private val random    = SecureRandom()
  private val password  = PasswordVerifier(password = Sensitive(Password), salt = Salt.random(random = random))
  private val challenge = Challenge.random(random = random)
  private val awaiting  = ClientHandshake.AwaitingIdentify(challenge = challenge, password = password)
  private val client    = IdentifiedClient(rpcVersion = 1, eventSubscriptions = Some(65615L))
  private val opening   = ClientHandshake.Opening(client = client)
  private val versions  =
    ObsVersions(obsStudioVersion = Some("31.0.2"), obsWebSocketVersion = "5.5.4", rpcVersion = 1)

  private val authentication = ObsAuthentication.respond(
    password   = Sensitive(Password),
    parameters = AuthenticationParameters(challenge = challenge, salt = password.salt),
  )

  private def identify(data: String): String = s"""{"op":1,"d":$data}"""

  private val goodIdentify = identify(data = s"""{"rpcVersion":1,"authentication":"$authentication"}""")

  private def closedWith(code: Int, event: HandshakeEvent, from: ClientHandshake = awaiting): Unit =
    from.on(event = event) shouldMatch {
      case ClientHandshake.Step(ClientHandshake.Closed, Close(error) :: _) => error.closeCode shouldBe code
    }

  private def unchanged(state: ClientHandshake, event: HandshakeEvent): Unit =
    state.on(event = event) shouldBe ClientHandshake.Step(next = state, actions = Nil)

  test("start sends Hello with OBS's versions, the challenge and the password's salt, then awaits Identify") {
    val step = ClientHandshake.start(versions = versions, password = password, challenge = challenge)
    step.next shouldBe awaiting
    step.actions shouldMatch { case List(Send(frame)) =>
      HandshakeCodec.decodeHello(text = frame) shouldBe Right(
        Hello(
          obsStudioVersion    = "31.0.2",
          obsWebSocketVersion = "5.5.4",
          rpcVersion          = 1,
          authentication      = Some(AuthenticationParameters(challenge = challenge, salt = password.salt)),
        )
      )
    }
  }

  test("each client fixture, with authentication for the live challenge, opens the session with its subscriptions") {
    IdentifyFixture.all foreach { fixture =>
      awaiting.on(event = Received(frame = fixture.frame(authentication = authentication))) shouldBe {
        val identified = IdentifiedClient(rpcVersion = 1, eventSubscriptions = Some(fixture.eventSubscriptions))
        ClientHandshake.Step(next = ClientHandshake.Opening(client = identified), actions = List(Open(identified)))
      }
    }
  }

  test("an Identify without eventSubscriptions opens the session without them") {
    awaiting.on(event = Received(frame = goodIdentify)) shouldBe ClientHandshake.Step(
      next    = ClientHandshake.Opening(client = IdentifiedClient(rpcVersion = 1, eventSubscriptions = None)),
      actions = List(Open(IdentifiedClient(rpcVersion = 1, eventSubscriptions = None))),
    )
  }

  test("rule 4: a frame that is not a JSON object closes with 4002") {
    Seq("not json", "[1]", "\"text\"", "") foreach { frame => closedWith(code = 4002, event = Received(frame)) }
  }

  test("rule 4: an op that is missing or not an integer closes with 4006") {
    Seq("""{"d":{}}""", """{"op":"1","d":{}}""", """{"op":1.5,"d":{}}""") foreach { frame =>
      closedWith(code = 4006, event = Received(frame))
    }
  }

  test("rule 4: a missing d closes with 4003, and a d that is not an object with 4004") {
    closedWith(code = 4003, event = Received("""{"op":1}"""))
    closedWith(code = 4004, event = Received("""{"op":1,"d":[]}"""))
  }

  test("rule 4: an op other than 1 closes with 4007") {
    closedWith(code = 4007, event = Received("""{"op":6,"d":{"requestType":"GetVersion","requestId":"1"}}"""))
  }

  test("rule 4: a missing rpcVersion closes with 4003") {
    closedWith(code = 4003, event = Received(identify(data = s"""{"authentication":"$authentication"}""")))
  }

  test("rule 4: a field of the wrong type closes with 4004") {
    Seq(
      s"""{"rpcVersion":"1","authentication":"$authentication"}""",
      """{"rpcVersion":1,"authentication":5}""",
      s"""{"rpcVersion":1,"authentication":"$authentication","eventSubscriptions":"all"}""",
    ) foreach { data => closedWith(code = 4004, event = Received(identify(data = data))) }
  }

  test("rule 4: an rpcVersion other than 1 closes with 4010") {
    closedWith(
      code  = 4010,
      event = Received(identify(data = s"""{"rpcVersion":2,"authentication":"$authentication"}""")),
    )
  }

  test("rule 4: a wrong, absent or null authentication closes with 4009") {
    Seq(
      s"""{"rpcVersion":1,"authentication":"${authentication.reverse}"}""",
      """{"rpcVersion":1}""",
      """{"rpcVersion":1,"authentication":null}""",
    ) foreach { data => closedWith(code = 4009, event = Received(identify(data = data))) }
  }

  test("rule 4: the password is checked before the rpcVersion, as OBS does") {
    closedWith(code = 4009, event = Received(identify(data = """{"rpcVersion":2,"authentication":"wrong"}""")))
  }

  test("rule 4: an authentication computed for another challenge closes with 4009") {
    val other = ClientHandshake.AwaitingIdentify(challenge = Challenge.random(random = random), password = password)
    closedWith(code = 4009, event = Received(goodIdentify), from = other)
  }

  test("rule 4: no Identify within the timeout closes with 1008") {
    closedWith(code = 1008, event = IdentifyTimeout)
  }

  test("awaiting Identify: a binary frame closes with 4002, and a disconnect just ends") {
    closedWith(code = 4002, event = ReceivedBinary)
    awaiting.on(event = Disconnected) shouldBe ClientHandshake.Step(next = ClientHandshake.Closed, actions = Nil)
  }

  test("awaiting Identify: upstream events without an upstream session change nothing") {
    unchanged(state = awaiting, event = UpstreamReady(negotiatedRpcVersion = 1))
    unchanged(state = awaiting, event = OpenFailed)
  }

  test("opening: the upstream's readiness sends Identified with its version and starts relaying") {
    opening.on(event = UpstreamReady(negotiatedRpcVersion = 1)) shouldBe ClientHandshake.Step(
      next    = ClientHandshake.Relaying,
      actions = List(Send(HandshakeCodec.encodeIdentified(identified = Identified(negotiatedRpcVersion = 1)))),
    )
  }

  test("opening: a failed upstream closes the client with 1011 (rule 9)") {
    opening.on(event = OpenFailed) shouldBe
      ClientHandshake.Step(next = ClientHandshake.Closed, actions = List(Close(HandshakeError.SessionUnavailable)))
    HandshakeError.SessionUnavailable.closeCode shouldBe 1011
  }

  test("opening: a second Identify closes with 4008 and ends the upstream, whatever its payload") {
    Seq(goodIdentify, """{"op":1,"d":{}}""", """{"op":1}""") foreach { frame =>
      opening.on(event = Received(frame)) shouldBe ClientHandshake.Step(
        next    = ClientHandshake.Closed,
        actions = List(Close(HandshakeError.AlreadyIdentified), EndUpstream),
      )
    }
    HandshakeError.AlreadyIdentified.closeCode shouldBe 4008
  }

  test("opening: another frame before Identified closes with OBS's code and ends the upstream") {
    Seq("""{"op":6,"d":{}}""" -> 4007, "not json" -> 4002, """{"d":{}}""" -> 4006) foreach { (frame, code) =>
      opening.on(event = Received(frame)) shouldMatch {
        case ClientHandshake.Step(ClientHandshake.Closed, List(Close(error), EndUpstream)) =>
          error.closeCode shouldBe code
      }
    }
    opening.on(event = ReceivedBinary) shouldMatch {
      case ClientHandshake.Step(ClientHandshake.Closed, List(Close(error), EndUpstream)) =>
        error.closeCode shouldBe 4002
    }
  }

  test("opening: a disconnect ends the upstream, and a late timeout changes nothing") {
    opening.on(event = Disconnected) shouldBe
      ClientHandshake.Step(next = ClientHandshake.Closed, actions = List(EndUpstream))
    unchanged(state = opening, event = IdentifyTimeout)
  }

  test("relaying: every client frame passes on unchanged, even one OBS would refuse") {
    Seq(goodIdentify, """{"op":6,"d":{"requestId":"x"}}""", "not json") foreach { frame =>
      ClientHandshake.Relaying.on(event = Received(frame)) shouldBe
        ClientHandshake.Step(next = ClientHandshake.Relaying, actions = List(Forward(frame)))
    }
  }

  test("relaying: a binary frame closes with 4002 and ends the upstream; a disconnect ends the upstream") {
    ClientHandshake.Relaying.on(event = ReceivedBinary) shouldMatch {
      case ClientHandshake.Step(ClientHandshake.Closed, List(Close(error), EndUpstream)) =>
        error.closeCode shouldBe 4002
    }
    ClientHandshake.Relaying.on(event = Disconnected) shouldBe
      ClientHandshake.Step(next = ClientHandshake.Closed, actions = List(EndUpstream))
  }

  test("relaying: late upstream events and a late timeout change nothing") {
    Seq(UpstreamReady(negotiatedRpcVersion = 1), OpenFailed, IdentifyTimeout) foreach { event =>
      unchanged(state = ClientHandshake.Relaying, event = event)
    }
  }

  test("closed: every event is absorbed") {
    Seq(Received(goodIdentify), ReceivedBinary, IdentifyTimeout, UpstreamReady(1), OpenFailed, Disconnected) foreach {
      event => unchanged(state = ClientHandshake.Closed, event = event)
    }
  }

  test("close reasons name no secret and fit a close frame") {
    val reasons = Seq(
      HandshakeError.AuthenticationFailed,
      HandshakeError.UnsupportedRpcVersion(requested = Int.MaxValue),
      HandshakeError.IdentifyTimedOut,
      HandshakeError.AlreadyIdentified,
      HandshakeError.SessionUnavailable,
    ).map(_.reason)
    reasons foreach { reason =>
      assert(reason.getBytes("UTF-8").length <= 123)
      reason shouldNotContain Password
    }
  }
