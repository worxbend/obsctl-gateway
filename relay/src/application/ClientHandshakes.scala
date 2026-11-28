package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.obs.Challenge
import com.worxbend.obsctl.relay.domain.{
  ClientConnection,
  ClientHandshake,
  ObsVersions,
  RelayConfigSource,
  SessionOpener,
}
import java.security.SecureRandom

/** Starts the handshake of each admitted client with the password current at that moment, so a new password applies to
  * new connections only.
  */
final class ClientHandshakes(configuration: RelayConfigSource, opener: SessionOpener, random: SecureRandom):
  def begin(versions: ObsVersions, connection: ClientConnection, caller: String): HandshakeSession =
    HandshakeSession.begin(
      start = ClientHandshake.start(
        versions  = versions,
        password  = configuration.current.password,
        challenge = Challenge.random(random = random),
      ),
      connection = connection,
      opener     = opener,
      caller     = caller,
    )
