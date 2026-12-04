package com.worxbend.obsctl.agent

import com.worxbend.obsctl.kernel.{CertificateFingerprint, Sensitive}
import java.net.{InetAddress, InetSocketAddress, Socket}
import java.io.{InputStream, OutputStream}
import java.security.cert.X509Certificate
import java.security.{KeyStore, SecureRandom}
import java.util.Arrays
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.{
  KeyManager,
  KeyManagerFactory,
  SSLContext,
  SSLServerSocket,
  SSLSocket,
  TrustManager,
  X509ExtendedTrustManager,
}
import scala.annotation.tailrec
import scala.util.Using
import scala.util.control.NonFatal

/** A TLS door in front of a plain relay listener. It requires a client certificate and records the one it saw. */
final class TlsDoor private (
  listener: SSLServerSocket,
  acceptor: Thread,
  seen:     AtomicReference[Option[CertificateFingerprint]],
  sockets:  ConcurrentLinkedQueue[Socket],
) extends AutoCloseable:
  def port: Int = listener.getLocalPort

  def clientFingerprint: CertificateFingerprint =
    seen.get().getOrElse(throw AssertionError("the agent presented no certificate"))

  def close(): Unit =
    try listener.close()
    catch case NonFatal(_) => ()
    sockets.forEach(TlsDoor.closeQuietly)
    acceptor.join(TlsDoor.JoinMillis)

object TlsDoor:
  private val JoinMillis           = 5_000
  private val ConnectTimeoutMillis = 5_000
  private val Password             = Sensitive("spike")

  def start(identityFile: java.nio.file.Path, relayPort: Int): TlsDoor =
    val seen     = AtomicReference[Option[CertificateFingerprint]](None)
    val sockets  = ConcurrentLinkedQueue[Socket]()
    val listener = listen(identityFile)
    val acceptor = Thread.ofVirtual().name("tls-door").start { () =>
      acceptLoop(listener = listener, relayPort = relayPort, seen = seen, sockets = sockets)
    }
    new TlsDoor(listener = listener, acceptor = acceptor, seen = seen, sockets = sockets)

  private def listen(identityFile: java.nio.file.Path): SSLServerSocket =
    val context = SSLContext.getInstance("TLS")
    context.init(keyManagers(identityFile), Array[TrustManager](AcceptAnyClient()), SecureRandom())
    context.getServerSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) match
      case server: SSLServerSocket =>
        server.setEnabledProtocols(Array("TLSv1.3"))
        server.setNeedClientAuth(true)
        server
      case other => throw IllegalStateException(s"expected an SSLServerSocket, got ${other.getClass.getName}")

  private def keyManagers(identityFile: java.nio.file.Path): Array[KeyManager] =
    val password = Password.reveal.toCharArray
    try
      val store = KeyStore.getInstance("PKCS12")
      Using.resource(java.nio.file.Files.newInputStream(identityFile))(stream => store.load(stream, password))
      val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
      factory.init(store, password)
      factory.getKeyManagers
    catch case NonFatal(_) => throw IllegalStateException(s"cannot load test identity $identityFile")
    finally Arrays.fill(password, '\u0000')

  private def acceptLoop(
    listener:  SSLServerSocket,
    relayPort: Int,
    seen:      AtomicReference[Option[CertificateFingerprint]],
    sockets:   ConcurrentLinkedQueue[Socket],
  ): Unit =
    while !listener.isClosed do
      try
        listener.accept() match
          case tls: SSLSocket =>
            sockets.add(tls)
            val _ = Thread.ofVirtual().name("tls-door-conn").start { () =>
              serve(tls = tls, relayPort = relayPort, seen = seen)
            }
          case other => throw IllegalStateException(s"expected an SSLSocket, got ${other.getClass.getName}")
      catch case _: java.io.IOException => ()

  private def serve(
    tls:       SSLSocket,
    relayPort: Int,
    seen:      AtomicReference[Option[CertificateFingerprint]],
  ): Unit =
    try
      tls.startHandshake()
      recordClient(tls = tls, seen      = seen)
      bridge(tls       = tls, relayPort = relayPort)
    catch case NonFatal(_) => closeQuietly(tls)

  private def recordClient(tls: SSLSocket, seen: AtomicReference[Option[CertificateFingerprint]]): Unit =
    val peer = tls.getSession.getPeerCertificates.head match
      case certificate: X509Certificate => CertificateFingerprint.of(certificate)
      case _                            => throw IllegalStateException("the client certificate was not X.509")
    seen.set(Some(peer))

  private def bridge(tls: SSLSocket, relayPort: Int): Unit =
    val plain = new Socket()
    try
      plain.connect(new InetSocketAddress("127.0.0.1", relayPort), ConnectTimeoutMillis)
      val stop = () =>
        closeQuietly(tls)
        closeQuietly(plain)
      val forward =
        Thread.ofVirtual().start(() => copy(from = tls.getInputStream, to = plain.getOutputStream, stop = stop))
      val back =
        Thread.ofVirtual().start(() => copy(from = plain.getInputStream, to = tls.getOutputStream, stop = stop))
      forward.join()
      back.join()
    finally
      closeQuietly(tls)
      closeQuietly(plain)

  private def copy(from: InputStream, to: OutputStream, stop: () => Unit): Unit =
    try transfer(from = from, to = to, buffer = new Array[Byte](8192))
    catch case _: java.io.IOException => ()
    finally stop()

  @tailrec
  private def transfer(from: InputStream, to: OutputStream, buffer: Array[Byte]): Unit =
    val read = from.read(buffer)
    if read >= 0 then
      to.write(buffer, 0, read)
      to.flush()
      transfer(from = from, to = to, buffer = buffer)

  private def closeQuietly(socket: Socket): Unit =
    try socket.close()
    catch case NonFatal(_) => ()

final private class AcceptAnyClient extends X509ExtendedTrustManager:
  override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit                 = ()
  override def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit = ()
  override def checkClientTrusted(
    chain:    Array[X509Certificate],
    authType: String,
    engine:   javax.net.ssl.SSLEngine,
  ): Unit =
    ()
  override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit                 = ()
  override def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit = ()
  override def checkServerTrusted(
    chain:    Array[X509Certificate],
    authType: String,
    engine:   javax.net.ssl.SSLEngine,
  ): Unit =
    ()
  override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
