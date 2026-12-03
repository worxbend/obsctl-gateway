package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.domain.ObsSessionRequest
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, Hello, Identify, ObsAuthentication, ObsCloseCode}
import com.worxbend.obsctl.protocol.tunnel.{ObsStatus, SessionFailure}

/** One step of the client side of the OBS handshake: a frame from OBS either asks for an answer and the next step, or
  * ends the handshake.
  */
private[adapter] enum HandshakeStep[+A]:
  case Answer(frame: String, next: String => HandshakeStep[A])
  case Done(value: A)
  case Failed(failure: SessionFailure)

/** The client side of the OBS handshake, without sockets: what to answer to each frame OBS sends before Identified. */
private[adapter] object ObsClientHandshake:
  private val GoingAway       = 1001
  private val AbnormalClosure = 1006

  /** Subscribing to nothing keeps the monitor from receiving the client's events. */
  private val NoEvents = 0L

  val Unreachable: ObsStatus =
    ObsStatus(reachable = false, obsStudioVersion = None, obsWebSocketVersion = None, rpcVersion = None)

  /** Hello, then Identify with the client's parameters and the local password, then Identified. */
  def session(request: ObsSessionRequest, password: Sensitive[String]): String => HandshakeStep[Int] =
    helloText =>
      withHello(text = helloText): hello =>
        val identify = Identify(
          rpcVersion         = request.rpcVersion,
          authentication     = hello.authentication.map(ObsAuthentication.respond(password = password, _)),
          eventSubscriptions = request.eventSubscriptions,
        )
        HandshakeStep.Answer(frame = HandshakeCodec.encodeIdentify(identify), next = identified)

  /** Hello alone carries the versions the relay needs (F3). */
  val probe: String => HandshakeStep[ObsStatus] =
    helloText => withHello(text = helloText)(hello => HandshakeStep.Done(value = statusOf(hello = hello)))

  /** Hello, then Identify at Hello's rpc version with no event subscriptions, then Identified. The socket stays open. */
  def watch(password: Sensitive[String]): String => HandshakeStep[ObsStatus] =
    helloText =>
      withHello(text = helloText): hello =>
        val identify = Identify(
          rpcVersion         = hello.rpcVersion,
          authentication     = hello.authentication.map(ObsAuthentication.respond(password = password, _)),
          eventSubscriptions = Some(NoEvents),
        )
        HandshakeStep.Answer(
          frame = HandshakeCodec.encodeIdentify(identify),
          next  = text => identifiedStatus(text = text, status = statusOf(hello = hello)),
        )

  /** Why OBS ended the connection before Identified. 1001 is OBS shutting down and 1006 a drop without a close frame:
    * either way OBS went away, it did not refuse the session.
    */
  def failureOnClose(code: Int): SessionFailure =
    if code == ObsCloseCode.AuthenticationFailed.code then SessionFailure.ObsAuthFailed
    else if code == GoingAway || code == AbnormalClosure then SessionFailure.ObsUnreachable
    else SessionFailure.ObsRejected

  private def statusOf(hello: Hello): ObsStatus =
    ObsStatus(
      reachable           = true,
      obsStudioVersion    = Option(hello.obsStudioVersion).filter(_ != Hello.UnknownObsStudioVersion),
      obsWebSocketVersion = Some(hello.obsWebSocketVersion),
      rpcVersion          = Some(hello.rpcVersion),
    )

  private def identifiedStatus(text: String, status: ObsStatus): HandshakeStep[ObsStatus] =
    HandshakeCodec
      .decodeIdentified(text)
      .fold(_ => HandshakeStep.Failed(failure = SessionFailure.ObsRejected), _ => HandshakeStep.Done(value = status))

  private def identified(text: String): HandshakeStep[Int] =
    HandshakeCodec
      .decodeIdentified(text)
      .fold(
        _ => HandshakeStep.Failed(failure = SessionFailure.ObsRejected),
        accepted => HandshakeStep.Done(value = accepted.negotiatedRpcVersion),
      )

  private def withHello[A](text: String)(next: Hello => HandshakeStep[A]): HandshakeStep[A] =
    HandshakeCodec.decodeHello(text).fold(_ => HandshakeStep.Failed(failure = SessionFailure.ObsRejected), next)
