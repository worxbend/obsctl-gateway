package com.worxbend.obsctl.spikes.t04

import io.ktor.client.{HttpClient, HttpClientConfig, HttpClientKt}
import io.ktor.client.engine.okhttp.{OkHttp, OkHttpConfig}
import io.ktor.client.plugins.websocket.{
  BuildersKt as WebSocketBuilders,
  DefaultClientWebSocketSession,
  WebSockets
}
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.websocket.{Frame, FrameCommonKt}
import kotlin.coroutines.{Continuation, EmptyCoroutineContext}
import kotlinx.coroutines.{BuildersKt, CoroutineScope}
import wvlet.uni.http.{Http, WebSocketContext, WebSocketHandler}

import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** What the server and the client each saw of one upgrade and one round trip.
  */
final case class Observed(
    requestedByClient: Option[String],
    responseStatus: String,
    responseHeaderNames: Set[String],
    echoedByServer: Option[String],
    greeting: String,
    echo: String
)

/** Says hello on open and echoes every text message, like a minimal OBS Hello
  * plus a reply.
  */
final class HelloEchoHandler extends WebSocketHandler:
  override def onOpen(ctx: WebSocketContext): Unit = ctx.send("hello")
  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    ctx.send(message)

/** Ktor client on the OkHttp engine, configured as SceneDeck Android configures
  * it (minus the JSON converter).
  */
final class SceneDeckLikeClient:
  private val Subprotocol = "obswebsocket.json"
  private val SubprotocolHeader = "Sec-WebSocket-Protocol"
  private val PingIntervalMillis = 20_000L

  private val client: HttpClient = HttpClientKt.HttpClient(
    OkHttp.INSTANCE,
    (config: HttpClientConfig[OkHttpConfig]) =>
      config.install(
        WebSockets.Plugin,
        (ws: WebSockets.Config) =>
          ws.setPingIntervalMillis(PingIntervalMillis)
          kotlin.Unit.INSTANCE
      )
      kotlin.Unit.INSTANCE
  )

  /** `client.webSocket("ws://127.0.0.1:<port>/", request = { header(Sec-WebSocket-Protocol, obswebsocket.json) }) { ... }`
    */
  def roundTrip(port: Int, requestedByClient: () => Option[String]): Observed =
    val observed = AtomicReference[Observed]()
    val _ = await[kotlin.Unit](continuation =>
      WebSocketBuilders.webSocket(
        client,
        s"ws://127.0.0.1:$port/",
        (request: HttpRequestBuilder) =>
          request.getHeaders().append(SubprotocolHeader, Subprotocol)
          kotlin.Unit.INSTANCE
        ,
        (
            session: DefaultClientWebSocketSession,
            _: Continuation[? >: kotlin.Unit]
        ) =>
          observed.set(
            exchange(session = session, requestedByClient = requestedByClient())
          )
          kotlin.Unit.INSTANCE
        ,
        continuation
      )
    )
    observed.get()

  def close(): Unit = client.close()

  private def exchange(
      session: DefaultClientWebSocketSession,
      requestedByClient: Option[String]
  ): Observed =
    val greeting = receiveText(session)
    val _ = await[kotlin.Unit](continuation =>
      session.send(Frame.Text("ping"), continuation)
    )
    val response = session.getCall().getResponse()
    Observed(
      requestedByClient = requestedByClient,
      responseStatus = response.getStatus().toString,
      responseHeaderNames = response.getHeaders().names().asScala.toSet,
      echoedByServer = Option(response.getHeaders().get(SubprotocolHeader)),
      greeting = greeting,
      echo = receiveText(session)
    )

  private def receiveText(session: DefaultClientWebSocketSession): String =
    await[Frame](continuation =>
      session.getIncoming().receive(continuation)
    ) match
      case text: Frame.Text => FrameCommonKt.readText(text)
      case other            => sys.error(s"expected a text frame, got $other")

  // Runs one Kotlin suspend call to completion on the calling thread.
  private def await[A](call: Continuation[? >: A] => AnyRef): A =
    BuildersKt.runBlocking(
      EmptyCoroutineContext.INSTANCE,
      (_: CoroutineScope, continuation: Continuation[? >: A]) =>
        call(continuation)
    )

object Main:
  def main(args: Array[String]): Unit =
    val requested = AtomicReference[Option[String]](None)
    val server = Http.server
      .withPort(0)
      .withWebSocketRoute("/") { request =>
        requested.set(request.header("Sec-WebSocket-Protocol"))
        HelloEchoHandler()
      }
      .start()
    val client = SceneDeckLikeClient()
    val outcome = Try(
      client.roundTrip(
        port = server.localPort,
        requestedByClient = () => requested.get()
      )
    ).toEither
    client.close()
    server.stop()
    outcome match
      case Right(seen) =>
        println(
          s"server saw Sec-WebSocket-Protocol request header: ${seen.requestedByClient}"
        )
        println(
          s"client saw status ${seen.responseStatus}, response headers ${seen.responseHeaderNames.toSeq.sorted}"
        )
        println(
          s"client saw Sec-WebSocket-Protocol response header: ${seen.echoedByServer}"
        )
        println(
          s"client received '${seen.greeting}', sent 'ping', received '${seen.echo}'"
        )
        println(
          "(a) YES: Ktor/OkHttp connected although Uni did not echo the requested subprotocol"
        )
      case Left(error) =>
        println(s"(a) NO: ${error.getClass.getName}: ${error.getMessage}")
        sys.exit(1)
