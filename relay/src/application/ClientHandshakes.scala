package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.protocol.obs.{Challenge, ObsCloseCode}
import com.worxbend.obsctl.relay.domain.{
  CallerRole,
  ClientConnection,
  ClientHandshake,
  ClientOrigin,
  ClientRefusal,
  ObsVersions,
  OpenClients,
  RelayConfigSource,
  SessionCapacity,
  SessionOpener,
  SessionPermit,
}
import java.security.SecureRandom
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.annotation.tailrec

/** Starts the handshake of each admitted client with the password current at that moment, so a new password applies to
  * new connections only. Every admitted socket stays reachable until it closes, because a session counts from the 101
  * response (SPEC 4.2 rule 7) and losing the agent closes those too. The same object hands out the slots, so a close
  * frees the one the filter reserved.
  */
final class ClientHandshakes(
  configuration: RelayConfigSource,
  opener:        SessionOpener,
  random:        SecureRandom,
  lockout:       ClientLockout,
  sessionLog:    SessionLog,
) extends OpenClients
    with SessionCapacity:
  private val open      = AtomicReference(Set.empty[OpenSocket])
  private val unadopted = AtomicReference(Set.empty[Permit])
  private val sessions  = AtomicInteger(0)
  private val pending   = AtomicInteger(0)

  def tryReserve(): Either[ClientRefusal, SessionPermit] =
    reapUnadopted()
    val limits = configuration.current.limits
    if !claim(counter = sessions, limit = limits.maxSessions) then Left(ClientRefusal.SessionLimit)
    else if !claim(counter = pending, limit = limits.maxPendingHandshakes) then
      sessions.decrementAndGet(): Unit
      Left(ClientRefusal.PendingHandshakes)
    else
      val permit = Permit(deadlineNanos = System.nanoTime() + limits.writeTimeout.toNanos)
      unadopted.updateAndGet(_ + permit): Unit
      Right(permit)

  /** The 101 is written after `tryReserve` returns. A failed write never opens a socket, so `onClose` cannot free it. */
  private def reapUnadopted(): Unit =
    val now = System.nanoTime()
    unadopted.get().foreach { permit =>
      if permit.past(nowNanos = now) then permit.expire()
    }

  def begin(
    versions:   ObsVersions,
    connection: ClientConnection,
    caller:     String,
    origin:     ClientOrigin,
  ): HandshakeSession =
    track(socket = OpenSocket(connection = connection, origin = origin))
    // The revocation pass already ran, and the watcher stores the file hash, so a socket admitted before that pass
    // is closed here or not at all.
    origin match
      case ClientOrigin.Tls(fingerprint) if !isTrustedClient(fingerprint = fingerprint) =>
        closeCertificate(
          fingerprint = fingerprint,
          code        = ObsCloseCode.SessionInvalidated.code,
          reason      = "certificate removed",
        )
        HandshakeSession.closed(connection = connection, opener = opener, caller = caller, sessionLog = sessionLog)
      case ClientOrigin.Plain | ClientOrigin.Tls(_) =>
        val config = configuration.current
        HandshakeSession.begin(
          start = ClientHandshake.start(
            versions  = versions,
            password  = config.password,
            challenge = Challenge.random(random = random),
          ),
          connection         = NotingClientClose(inner = connection, caller = caller),
          opener             = opener,
          caller             = caller,
          identifyTimeout    = config.limits.identifyTimeout,
          outboundLimitBytes = config.limits.maxMessageBytes,
          sessionLog         = sessionLog,
        )

  private def isTrustedClient(fingerprint: CertificateFingerprint): Boolean =
    configuration.current.trust.roleOf(fingerprint = fingerprint) match
      case Some(CallerRole.Client(_))    => true
      case Some(CallerRole.Agent) | None => false

  /** The socket closed on its own; `closeAll` no longer needs it. */
  def forget(connection: ClientConnection): Unit =
    open.updateAndGet(_.filterNot(_.connection == connection)): Unit

  def closeAll(code: Int, reason: String): Unit =
    open.getAndSet(Set.empty).foreach(_.connection.close(code = code, reason = reason))

  def closePlainDoor(code: Int, reason: String): Unit =
    closeMatching(code = code, reason = reason)(_ == ClientOrigin.Plain)

  def closeCertificate(fingerprint: CertificateFingerprint, code: Int, reason: String): Unit =
    closeMatching(code = code, reason = reason) {
      case ClientOrigin.Tls(held) => held == fingerprint
      case ClientOrigin.Plain     => false
    }

  private def closeMatching(code: Int, reason: String)(matches: ClientOrigin => Boolean): Unit =
    take(matches = matches).foreach(_.connection.close(code = code, reason = reason))

  @tailrec
  private def take(matches: ClientOrigin => Boolean): Set[OpenSocket] =
    val current         = open.get()
    val (gone, staying) = current.partition(socket => matches(socket.origin))
    if open.compareAndSet(current, staying) then gone else take(matches = matches)

  private def track(socket: OpenSocket): Unit =
    open.updateAndGet(_ + socket): Unit

  /** One slot, or none. A failed compare retries; a full counter does not. */
  @tailrec
  private def claim(counter: AtomicInteger, limit: Int): Boolean =
    val held = counter.get()
    if held >= limit then false
    else if counter.compareAndSet(held, held + 1) then true
    else claim(counter = counter, limit = limit)

  /** Unadopted until the socket exists, pending until Identified has been sent, then a session until the socket closes. */
  final private class Permit(deadlineNanos: Long) extends SessionPermit:
    private val phase = AtomicReference(PermitPhase.Unadopted)

    def adopt(): Unit =
      if phase.compareAndSet(PermitPhase.Unadopted, PermitPhase.Pending) then drop()

    def identified(): Unit =
      if phase.compareAndSet(PermitPhase.Pending, PermitPhase.Identified) then pending.decrementAndGet(): Unit

    def release(): Unit =
      drop()
      phase.getAndSet(PermitPhase.Released) match
        case PermitPhase.Unadopted | PermitPhase.Pending =>
          pending.decrementAndGet(): Unit
          sessions.decrementAndGet(): Unit
        case PermitPhase.Identified => sessions.decrementAndGet(): Unit
        case PermitPhase.Released   => ()

    private[ClientHandshakes] def past(nowNanos: Long): Boolean = nowNanos - deadlineNanos >= 0

    /** Only an upgrade that is still waiting on its 101. A socket that already called `adopt` keeps its slot. */
    private[ClientHandshakes] def expire(): Unit =
      if phase.compareAndSet(PermitPhase.Unadopted, PermitPhase.Released) then
        pending.decrementAndGet(): Unit
        sessions.decrementAndGet(): Unit
        drop()

    private def drop(): Unit =
      unadopted.updateAndGet(_ - this): Unit

  final private case class OpenSocket(connection: ClientConnection, origin: ClientOrigin)

  private enum PermitPhase:
    case Unadopted, Pending, Identified, Released

  /** Counts a close toward lockout, then closes the socket the filter tracked. `closeAll` uses that socket directly
    * and never counts, which is right: it closes with 1012, not 4009.
    */
  final private class NotingClientClose(inner: ClientConnection, caller: String) extends ClientConnection:
    def send(frame: String): Unit = inner.send(frame = frame)

    def close(code: Int, reason: String): Unit =
      lockout.record(
        caller   = caller,
        code     = code,
        nowNanos = System.nanoTime(),
        policy   = configuration.current.lockout,
      )
      inner.close(code = code, reason = reason)

    def identified(): Unit = inner.identified()
