package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.protocol.obs.{
  AuthenticationParameters,
  Challenge,
  DecodeError,
  HandshakeCodec,
  Identified,
  PasswordVerifier,
}

/** One client session from Hello to its end (SPEC 4.7, Session handshake): `AwaitingIdentify → Opening → Relaying →
  * Closed`. Pure: each event gives the next state and the actions its owner carries out, so no socket is needed to
  * test it. Frames are parsed only before Identified (SPEC 4.2 rule 6).
  */
enum ClientHandshake:
  /** Hello is out. The password is the one current when the client connected. */
  case AwaitingIdentify(challenge: Challenge, password: PasswordVerifier)

  /** The client is authenticated and its upstream session is being opened. */
  case Opening(client: IdentifiedClient)

  /** Identified is out; frames pass through. */
  case Relaying
  case Closed

  def on(event: HandshakeEvent): ClientHandshake.Step = this match
    case awaiting: AwaitingIdentify => ClientHandshake.awaitingIdentify(state = awaiting, event = event)
    case opening: Opening           => ClientHandshake.opening(state = opening, event = event)
    case Relaying                   => ClientHandshake.relaying(event = event)
    case Closed                     => ClientHandshake.Step(next = Closed, actions = Nil)

object ClientHandshake:
  /** The state a step leads to, and what its owner must do, in order. */
  final case class Step(next: ClientHandshake, actions: List[HandshakeAction])

  /** The only rpcVersion obs-websocket 5 speaks (SPEC 4.2 rule 4). */
  private val SupportedRpcVersion = 1

  // A binary frame is no JSON text; OBS closes one on a JSON session with 4002.
  private val BinaryFrame = HandshakeError.Undecodable(error = DecodeError.Malformed)

  /** Sends Hello with OBS's versions, a challenge new for this connection and the password's salt (SPEC 4.2 rule 3). */
  def start(versions: ObsVersions, password: PasswordVerifier, challenge: Challenge): Step =
    val hello = versions.hello(authentication = AuthenticationParameters(challenge = challenge, salt = password.salt))
    Step(
      next    = AwaitingIdentify(challenge = challenge, password = password),
      actions = List(HandshakeAction.Send(frame = HandshakeCodec.encodeHello(hello = hello))),
    )

  private def awaitingIdentify(state: AwaitingIdentify, event: HandshakeEvent): Step = event match
    case HandshakeEvent.Received(frame) => identify(state = state, frame = frame)
    case HandshakeEvent.ReceivedBinary  => close(error = BinaryFrame)
    case HandshakeEvent.IdentifyTimeout => close(error = HandshakeError.IdentifyTimedOut)
    case HandshakeEvent.Disconnected    => Step(next = Closed, actions = Nil)
    // No upstream session exists yet to be ready or to fail.
    case HandshakeEvent.UpstreamReady(_) | HandshakeEvent.OpenFailed => stay(state = state)

  private def opening(state: Opening, event: HandshakeEvent): Step = event match
    case HandshakeEvent.Received(frame)                     => closeBoth(error = beforeIdentified(frame = frame))
    case HandshakeEvent.ReceivedBinary                      => closeBoth(error = BinaryFrame)
    case HandshakeEvent.UpstreamReady(negotiatedRpcVersion) => identified(negotiatedRpcVersion = negotiatedRpcVersion)
    case HandshakeEvent.OpenFailed                          => close(error = HandshakeError.SessionUnavailable)
    case HandshakeEvent.Disconnected                        => endUpstream
    case HandshakeEvent.IdentifyTimeout                     => stay(state = state)

  private def relaying(event: HandshakeEvent): Step = event match
    case HandshakeEvent.Received(frame) => Step(next = Relaying, actions = List(HandshakeAction.Forward(frame = frame)))
    case HandshakeEvent.ReceivedBinary  => closeBoth(error = BinaryFrame)
    case HandshakeEvent.Disconnected    => endUpstream
    // Ending a session that is relaying is close propagation (SPEC 4.2 rule 8, T2.1).
    case HandshakeEvent.UpstreamReady(_) | HandshakeEvent.OpenFailed | HandshakeEvent.IdentifyTimeout =>
      stay(state = Relaying)

  private def identify(state: AwaitingIdentify, frame: String): Step =
    verify(state = state, frame = frame) match
      case Right(client) => Step(next = Opening(client = client), actions = List(HandshakeAction.Open(client = client)))
      case Left(error)   => close(error = error)

  // OBS checks the password before the rpcVersion, so a guess with a wrong rpcVersion still counts toward lockout.
  private def verify(state: AwaitingIdentify, frame: String): Either[HandshakeError, IdentifiedClient] =
    for
      identify <-
        HandshakeCodec.decodeIdentify(text = frame).left.map(error => HandshakeError.Undecodable(error = error))
      _ <- Either.cond(
             state.password.matches(authentication = identify.authentication, challenge = state.challenge),
             (),
             HandshakeError.AuthenticationFailed,
           )
      _ <- Either.cond(
             identify.rpcVersion == SupportedRpcVersion,
             (),
             HandshakeError.UnsupportedRpcVersion(requested = identify.rpcVersion),
           )
    yield IdentifiedClient(rpcVersion = identify.rpcVersion, eventSubscriptions = identify.eventSubscriptions)

  /** A frame after the one Identify and before Identified, judged as OBS does: the frame, then its `op`. A frame with
    * the Identify `op` is a second Identify, whatever its payload.
    */
  private def beforeIdentified(frame: String): HandshakeError =
    HandshakeCodec.decodeIdentify(text = frame) match
      case Left(error @ (DecodeError.Malformed | DecodeError.InvalidOpCode | DecodeError.UnexpectedOpCode(_))) =>
        HandshakeError.Undecodable(error = error)
      case Left(DecodeError.MissingField(_) | DecodeError.WrongFieldType(_)) | Right(_) =>
        HandshakeError.AlreadyIdentified

  private def identified(negotiatedRpcVersion: Int): Step =
    val frame = HandshakeCodec.encodeIdentified(identified = Identified(negotiatedRpcVersion = negotiatedRpcVersion))
    Step(next = Relaying, actions = List(HandshakeAction.Send(frame = frame)))

  private def stay(state: ClientHandshake): Step = Step(next = state, actions = Nil)

  private val endUpstream: Step = Step(next = Closed, actions = List(HandshakeAction.EndUpstream))

  private def close(error: HandshakeError): Step =
    Step(next = Closed, actions = List(HandshakeAction.Close(error = error)))

  private def closeBoth(error: HandshakeError): Step =
    Step(next = Closed, actions = List(HandshakeAction.Close(error = error), HandshakeAction.EndUpstream))
