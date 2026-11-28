package com.worxbend.obsctl.testkit

import com.worxbend.obsctl.protocol.obs.{
  DecodeError,
  HandshakeCodec,
  Hello,
  Identified,
  Identify,
  ObsCloseCode,
  PasswordVerifier,
}
import java.util.concurrent.atomic.AtomicReference
import wvlet.uni.http.{WebSocketContext, WebSocketHandler}
import wvlet.uni.json.JSON.{JSONArray, JSONBoolean, JSONLong, JSONObject, JSONString, JSONValue}

/** One client connection to the fake, answering the way OBS does: Hello at once, one Identify, then requests,
  * batches and Reidentify. Uni calls the handler methods on the connection's own thread; `emit` and the closes come
  * from other threads, which Uni allows (T0.5 d).
  */
final private[testkit] class FakeObsConnection(
  val id:   Int,
  hello:    Hello,
  verifier: Option[PasswordVerifier],
  server:   FakeObsConnection.Server,
) extends WebSocketHandler:
  import FakeObsConnection.*

  private val context = AtomicReference[Option[WebSocketContext]](None)
  private val phase   = AtomicReference[Phase](Phase.Handshaking)

  def isIdentified: Boolean = phase.get() match
    case Phase.Handshaking => false
    case Phase.Serving(_)  => true

  /** Sends the event when this connection is identified and subscribed to one of the bits of `eventIntent`. */
  def deliver(eventIntent: Long, event: String): Boolean =
    val isSubscribed = phase.get() match
      case Phase.Handshaking                 => false
      case Phase.Serving(eventSubscriptions) => (eventSubscriptions & eventIntent) != 0L
    context.get().filter(_ => isSubscribed).foreach(_.send(event))
    isSubscribed

  def close(code: Int, reason: String): Unit = context.get().foreach(_.close(code, reason))

  override def onOpen(ctx: WebSocketContext): Unit =
    context.set(Some(ctx))
    ctx.send(HandshakeCodec.encodeHello(hello))

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    server.received(frame = ReceivedFrame(connection = id, text = message))
    val answer = phase.get() match
      case Phase.Handshaking => identify(text = message)
      case Phase.Serving(_)  => FakeObsWire.envelope(text = message).left.map(refusal).flatMap(serve)
    answer.fold(refused => ctx.close(refused.code, refused.reason), ctx.send)

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit = server.closed(connection = this)

  private def identify(text: String): Either[Refusal, String] =
    HandshakeCodec.decodeIdentify(text).left.map(refusal).flatMap(admit)

  private def admit(identify: Identify): Either[Refusal, String] =
    if identify.rpcVersion != RpcVersion then
      Left(Refusal(code = ObsCloseCode.UnsupportedRpcVersion.code, reason = "Invalid `rpcVersion`."))
    else if !isPasswordAccepted(identify = identify) then
      Left(Refusal(code = ObsCloseCode.AuthenticationFailed.code, reason = "Authentication failed."))
    else
      phase.set(Phase.Serving(eventSubscriptions = identify.eventSubscriptions.getOrElse(AllLowVolumeEvents)))
      Right(identified)

  private def isPasswordAccepted(identify: Identify): Boolean =
    verifier.forall: password =>
      hello.authentication.exists(parameters => password.matches(identify.authentication, parameters.challenge))

  private def serve(envelope: Envelope): Either[Refusal, String] =
    envelope.op match
      case IdentifyOp                 => Left(AlreadyIdentified)
      case ReidentifyOp               => reidentify(data = envelope.data)
      case FakeObsWire.RequestOp      => request(data = envelope.data)
      case FakeObsWire.RequestBatchOp => batch(data = envelope.data)
      case _                          => Left(Refusal(code = UnknownOpCode, reason = "Unknown OpCode"))

  /** An absent `eventSubscriptions` keeps the current subscriptions. */
  private def reidentify(data: JSONObject): Either[Refusal, String] =
    data.get("eventSubscriptions") match
      case None                       => Right(identified)
      case Some(JSONLong(subscribed)) =>
        phase.set(Phase.Serving(eventSubscriptions = subscribed))
        Right(identified)
      case Some(_) => Left(refusal(error = DecodeError.WrongFieldType(name = "eventSubscriptions")))

  private def request(data: JSONObject): Either[Refusal, String] =
    required(data = data, name = "requestId").map: requestId =>
      val requestType = text(value = data.get("requestType"))
      FakeObsWire.requestResponse(
        requestType = requestType.getOrElse(""),
        requestId   = requestId,
        reply       = server.replyTo(requestType = requestType),
      )

  private def batch(data: JSONObject): Either[Refusal, String] =
    for
      requestId     <- required(data = data, name = "requestId")
      requests      <- requestList(data = data)
      haltOnFailure <- data.get("haltOnFailure") match
                         case None                     => Right(false)
                         case Some(JSONBoolean(isSet)) => Right(isSet)
                         case Some(_) => Left(refusal(error = DecodeError.WrongFieldType(name = "haltOnFailure")))
    yield FakeObsWire.batchResponse(
      requestId = requestId,
      results   = results(requests = requests, haltOnFailure = haltOnFailure),
    )

  private def requestList(data: JSONObject): Either[Refusal, Vector[JSONObject]] =
    required(data = data, name = "requests").flatMap:
      case JSONArray(entries) => Right(entries.toVector.map(asObject))
      case _                  => Left(refusal(error = DecodeError.WrongFieldType(name = "requests")))

  /** One result per request, in order; a halting batch stops after the first failure, as OBS does. */
  private def results(requests: Vector[JSONObject], haltOnFailure: Boolean): Vector[JSONObject] =
    val answered = requests.map: entry =>
      val requestType = text(value = entry.get("requestType"))
      val reply       = server.replyTo(requestType = requestType)
      reply -> FakeObsWire.batchResult(
        requestType = requestType.getOrElse(""),
        requestId   = entry.get("requestId"),
        reply       = reply,
      )
    val kept =
      if haltOnFailure then
        val (succeeded, rest) = answered.span((reply, _) => reply.isSuccess)
        succeeded ++ rest.take(1)
      else answered
    kept.map((_, result) => result)

object FakeObsConnection:
  /** What a connection needs from the server that owns it. */
  private[testkit] trait Server:
    def received(frame: ReceivedFrame): Unit
    def closed(connection: FakeObsConnection): Unit
    def replyTo(requestType: Option[String]): FakeObsReply

  private enum Phase:
    case Handshaking
    case Serving(eventSubscriptions: Long)

  final private case class Refusal(code: Int, reason: String)

  private val RpcVersion   = 1
  private val IdentifyOp   = 1L
  private val ReidentifyOp = 3L

  /** OBS's `EventSubscription::All`, its default when Identify has no `eventSubscriptions`; excludes high-volume events.
    */
  private val AllLowVolumeEvents = 2047L

  /** obs-websocket `UnknownOpCode`, which `ObsCloseCode` does not name yet. */
  private val UnknownOpCode = 4006

  private val AlreadyIdentified = Refusal(
    code   = ObsCloseCode.AlreadyIdentified.code,
    reason = "You are already Identified with the obs-websocket server.",
  )

  private val identified: String = HandshakeCodec.encodeIdentified(Identified(negotiatedRpcVersion = RpcVersion))

  /** Names the field only, never its value. */
  private def refusal(error: DecodeError): Refusal = Refusal(code = error.closeCode.code, reason = error.toString)

  private def required(data: JSONObject, name: String): Either[Refusal, JSONValue] =
    data.get(name).toRight(refusal(error = DecodeError.MissingField(name = name)))

  private def text(value: Option[JSONValue]): Option[String] = value.collect { case JSONString(found) => found }

  private def asObject(value: JSONValue): JSONObject = value match
    case entry: JSONObject => entry
    case _                 => JSONObject.empty
