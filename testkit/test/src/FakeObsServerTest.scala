package com.worxbend.obsctl.testkit

import com.worxbend.obs.websocket.client.{Next, ObsConfig, ObsError, PasswordProvider}
import com.worxbend.obs.websocket.client.protocol.JsonValue
import com.worxbend.obs.websocket.client.protocol.requests.GetVersion
import com.worxbend.obs.websocket.client.transport.sttp.SttpObsClient
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{DecodeError, HandshakeCodec, Identify, ObsAuthentication, ObsCloseCode}
import java.net.URI
import scala.util.Using
import wvlet.uni.json.JSON
import wvlet.uni.json.JSON.{JSONArray, JSONLong, JSONObject, JSONString}
import wvlet.uni.test.*

class FakeObsServerTest extends UniTest:
  private val password       = "fake-obs-password"
  private val protectedFake  = FakeObsSettings.withPassword(password = Sensitive(password))
  private val sceneEventMask = 4L     // EventSubscription::Scenes
  private val meterEventMask = 65536L // EventSubscription::InputVolumeMeters, high volume

  private def withFake[A](settings: FakeObsSettings)(body: FakeObsServer => A): A =
    Using.resource(FakeObsServer.start(settings = settings))(body)

  private def sttpConfig(fake: FakeObsServer, secret: Option[String]): ObsConfig =
    ObsConfig(uri = fake.url, passwordProvider = PasswordProvider.fixed(value = secret))

  /** Completes the handshake on the wire and returns the client, identified. */
  private def identified(fake: FakeObsServer, eventSubscriptions: Option[Long]): RecordingClient =
    val client         = RecordingClient.connect(url = fake.url)
    val hello          = HandshakeCodec.decodeHello(client.nextText()).fold(error => fail(error.toString), identity)
    val authentication = hello.authentication.map(parameters =>
      ObsAuthentication.respond(password = Sensitive(password), parameters = parameters)
    )
    client.send(
      HandshakeCodec.encodeIdentify(
        Identify(rpcVersion = 1, authentication = authentication, eventSubscriptions = eventSubscriptions)
      )
    )
    HandshakeCodec.decodeIdentified(client.nextText()).map(_.negotiatedRpcVersion) shouldBe Right(1)
    client

  private def message(text: String): JSONObject =
    JSON.parse(text) match
      case found: JSONObject => found
      case other             => fail(s"not an object: ${other}")

  private def data(text: String): JSONObject =
    message(text = text).get("d") match
      case Some(payload: JSONObject) => payload
      case other                     => fail(s"no object d: ${other}")

  private def requestFrame(requestType: String, requestId: String): String =
    s"""{"op":6,"d":{"requestType":"${requestType}","requestId":"${requestId}"}}"""

  test("obs-websocket-client-sttp connects with the password and calls GetVersion") {
    withFake(settings = protectedFake) { fake =>
      val version = SttpObsClient.connect(config = sttpConfig(fake = fake, secret = Some(password)))(use =
        _.request(request = GetVersion())
      ).flatten.fold(error => fail(error.toString), identity)
      version.obsVersion shouldBe "31.1.2"
      version.obsWebSocketVersion shouldBe "5.6.3"
      version.rpcVersion shouldBe BigDecimal(1)
      version.availableRequests shouldContain "GetVersion"
      version.supportedImageFormats shouldContain "png"
      version.platform shouldBe "ubuntu"
      version.platformDescription shouldNotBe ""
    }
  }

  test("obs-websocket-client-sttp connects without a password when the password is off") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      SttpObsClient.connect(config = sttpConfig(fake = fake, secret = None))(use =
        _.request(request = GetVersion()).map(_.obsVersion)
      ).flatten shouldBe Right("31.1.2")
    }
  }

  test("a wrong password is closed with 4009") {
    withFake(settings = protectedFake) { fake =>
      SttpObsClient.connect(config = sttpConfig(fake = fake, secret = Some("wrong")))(use = _ => ()) match
        case Left(ObsError.Authentication(_, closeCode)) => closeCode shouldBe Some(4009)
        case other                                       => fail(s"expected an authentication failure: ${other}")
    }
  }

  test("a second Identify is closed with 4008") {
    withFake(settings = protectedFake) { fake =>
      val client = identified(fake = fake, eventSubscriptions = None)
      client.send(HandshakeCodec.encodeIdentify(Identify(
        rpcVersion         = 1,
        authentication     = None,
        eventSubscriptions = None,
      )))
      client.awaitClose().code shouldBe ObsCloseCode.AlreadyIdentified.code
    }
  }

  test("a scripted event reaches obs-websocket-client-sttp") {
    withFake(settings = protectedFake) { fake =>
      val event = SttpObsClient.connect(config = sttpConfig(fake = fake, secret = Some(password))) { session =>
        session.withRawEvents(eventTypes = Set("CurrentProgramSceneChanged")) { subscription =>
          fake.emit(
            eventType   = "CurrentProgramSceneChanged",
            eventIntent = sceneEventMask,
            eventData   = """{"sceneName":"Scene 2","sceneUuid":"5e6a7c1d-0b2f-4f5e-9a51-3c8d2b7e9f10"}""",
          ) shouldBe 1
          subscription.next()
        }
      }.flatten
      event match
        case Right(Next.Item(received)) =>
          received.eventType shouldBe "CurrentProgramSceneChanged"
          received.eventData.fields.get("sceneName") shouldBe Some(JsonValue.Str(value = "Scene 2"))
        case other => fail(s"expected the event: ${other}")
    }
  }

  test("a request is answered with its requestId and the scripted reply") {
    val settings = FakeObsSettings.noPassword.copy(replies =
      Map("GetCurrentProgramScene" -> FakeObsReply.success(responseData = """{"sceneName":"Main"}"""))
    )
    withFake(settings = settings) { fake =>
      val client = identified(fake = fake, eventSubscriptions = None)
      client.send(requestFrame(requestType = "GetCurrentProgramScene", requestId = "obs-stats-poll"))
      val response = client.nextText()
      message(text = response).get("op") shouldBe Some(JSONLong(7L))
      val payload = data(text = response)
      payload.get("requestId") shouldBe Some(JSONString("obs-stats-poll"))
      payload.get("requestType") shouldBe Some(JSONString("GetCurrentProgramScene"))
      payload.get("responseData").map(_.toJSON) shouldBe Some("""{"sceneName":"Main"}""")
    }
  }

  test("an unknown request type is answered with status 204, as OBS does") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val client = identified(fake = fake, eventSubscriptions = None)
      client.send(requestFrame(requestType = "NoSuchRequest", requestId = "7"))
      val payload = data(text = client.nextText())
      payload.get("requestId") shouldBe Some(JSONString("7"))
      payload.get("requestStatus").map(_.toJSON) shouldBe
        Some("""{"result":false,"code":204,"comment":"Your request type is not valid."}""")
    }
  }

  test("a batch is answered with its requestId and one result per request, each with its own requestId") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val client = identified(fake = fake, eventSubscriptions = None)
      client.send(
        """{"op":8,"d":{"requestId":"batch-1","requests":[
          |{"requestType":"GetVersion","requestId":"a"},{"requestType":"NoSuchRequest"},{"requestType":"GetVersion"}]}}"""
          .stripMargin
      )
      val payload = data(text = client.nextText())
      payload.get("requestId") shouldBe Some(JSONString("batch-1"))
      payload.get("results") match
        case Some(JSONArray(results)) =>
          val entries = results.collect { case entry: JSONObject => entry }
          entries.map(_.get("requestId")) shouldBe Vector(Some(JSONString("a")), None, None)
          entries.map(_.get("requestType")) shouldBe
            Vector("GetVersion", "NoSuchRequest", "GetVersion").map(name => Some(JSONString(name)))
        case other => fail(s"no results: ${other}")
    }
  }

  test("a batch with haltOnFailure stops after the first failure") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val client = identified(fake = fake, eventSubscriptions = None)
      client.send(
        """{"op":8,"d":{"requestId":"b","haltOnFailure":true,"requests":[
          |{"requestType":"GetVersion"},{"requestType":"NoSuchRequest"},{"requestType":"GetVersion"}]}}""".stripMargin
      )
      data(text = client.nextText()).get("results").collect { case JSONArray(results) => results.size } shouldBe
        Some(2)
    }
  }

  test("the received record keeps an Identify without eventSubscriptions as it was sent") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      identified(fake = fake, eventSubscriptions = None): Unit
      val identify = fake.received.map(_.text).headOption.map(HandshakeCodec.decodeIdentify)
      identify shouldBe Some(Right(Identify(rpcVersion = 1, authentication = None, eventSubscriptions = None)))
      fake.received.map(_.connection) shouldBe Vector(1)
    }
  }

  test("without eventSubscriptions a connection gets low-volume events but no meters, as OBS defaults") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val client = identified(fake = fake, eventSubscriptions = None)
      fake.emit(eventType = "InputVolumeMeters", eventIntent = meterEventMask, eventData = "{}") shouldBe 0
      fake.emit(eventType = "SceneCreated", eventIntent = sceneEventMask, eventData = "{}") shouldBe 1
      data(text = client.nextText()).get("eventType") shouldBe Some(JSONString("SceneCreated"))
    }
  }

  test("Reidentify changes the subscriptions and is answered with Identified") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val client = identified(fake = fake, eventSubscriptions = Some(0L))
      client.send(s"""{"op":3,"d":{"eventSubscriptions":${meterEventMask}}}""")
      HandshakeCodec.decodeIdentified(client.nextText()).map(_.negotiatedRpcVersion) shouldBe Right(1)
      fake.emit(eventType = "InputVolumeMeters", eventIntent = meterEventMask, eventData = "{}") shouldBe 1
    }
  }

  test("a frame before Identify that is not JSON is closed with its decode error's code") {
    withFake(settings = protectedFake) { fake =>
      val client = RecordingClient.connect(url = fake.url)
      client.nextText(): Unit
      client.send("not json")
      client.awaitClose().code shouldBe DecodeError.Malformed.closeCode.code
    }
  }

  test("an Identify with another rpcVersion is closed with 4010") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val client = RecordingClient.connect(url = fake.url)
      client.nextText(): Unit
      client.send(HandshakeCodec.encodeIdentify(Identify(
        rpcVersion         = 2,
        authentication     = None,
        eventSubscriptions = None,
      )))
      client.awaitClose().code shouldBe ObsCloseCode.UnsupportedRpcVersion.code
    }
  }

  test("a wrong password is closed with 4009 even when rpcVersion is also wrong, as OBS checks the password first") {
    withFake(settings = protectedFake) { fake =>
      val client = RecordingClient.connect(url = fake.url)
      client.nextText(): Unit
      client.send(HandshakeCodec.encodeIdentify(Identify(
        rpcVersion         = 2,
        authentication     = Some("wrong"),
        eventSubscriptions = None,
      )))
      client.awaitClose().code shouldBe ObsCloseCode.AuthenticationFailed.code
    }
  }

  test("after Identified a frame without an op is closed with 4006, as OBS does") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val client = identified(fake = fake, eventSubscriptions = None)
      client.send("""{"d":{"requestType":"GetVersion","requestId":"1"}}""")
      client.awaitClose().code shouldBe ObsCloseCode.UnknownOpCode.code
    }
  }

  test("after Identified a frame whose op is not an integer is closed with 4006, as OBS does") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val client = identified(fake = fake, eventSubscriptions = None)
      client.send("""{"op":"6","d":{"requestType":"GetVersion","requestId":"1"}}""")
      client.awaitClose().code shouldBe ObsCloseCode.UnknownOpCode.code
    }
  }

  test("closeConnections closes every connection with the forced code") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val first  = identified(fake = fake, eventSubscriptions = None)
      val second = identified(fake = fake, eventSubscriptions = None)
      fake.identifiedConnections shouldBe 2
      fake.closeConnections(code = 4011, reason = "forced")
      first.awaitClose() shouldBe Closed(code = 4011, reason = "forced")
      second.awaitClose() shouldBe Closed(code = 4011, reason = "forced")
    }
  }

  test("kill drops the connection without a close frame") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val client = identified(fake = fake, eventSubscriptions = None)
      fake.kill()
      client.awaitClose().code shouldBe 1006
    }
  }

  test("stop closes with 1001 and a new fake can start on the same port") {
    val first  = FakeObsServer.start(settings = FakeObsSettings.noPassword)
    val url    = first.url
    val client = identified(fake = first, eventSubscriptions = None)
    first.stop()
    client.awaitClose().code shouldBe 1001
    withFake(settings = first.settings.copy(port = URI(url).getPort)) { again =>
      again.url shouldBe url
      identified(fake = again, eventSubscriptions = None): Unit
      again.identifiedConnections shouldBe 1
    }
  }
