package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.obs.Challenge
import com.worxbend.obsctl.relay.domain.{
  ClientConnection,
  ClientHandshake,
  ObsVersions,
  OpenClients,
  RelayConfigSource,
  SessionOpener,
}
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference

/** Starts the handshake of each admitted client with the password current at that moment, so a new password applies to
  * new connections only. Every admitted socket stays reachable until it closes, because a session counts from the 101
  * response (SPEC 4.2 rule 7) and losing the agent closes those too.
  */
final class ClientHandshakes(configuration: RelayConfigSource, opener: SessionOpener, random: SecureRandom)
    extends OpenClients:
  private val open = AtomicReference(Set.empty[ClientConnection])

  def begin(versions: ObsVersions, connection: ClientConnection, caller: String): HandshakeSession =
    track(connection = connection)
    HandshakeSession.begin(
      start = ClientHandshake.start(
        versions  = versions,
        password  = configuration.current.password,
        challenge = Challenge.random(random = random),
      ),
      connection      = connection,
      opener          = opener,
      caller          = caller,
      identifyTimeout = configuration.current.limits.identifyTimeout,
    )

  /** The socket closed on its own; `closeAll` no longer needs it. */
  def forget(connection: ClientConnection): Unit =
    open.updateAndGet(_ - connection): Unit

  def closeAll(code: Int, reason: String): Unit =
    open.getAndSet(Set.empty).foreach(_.close(code = code, reason = reason))

  private def track(connection: ClientConnection): Unit =
    open.updateAndGet(_ + connection): Unit
