package com.worxbend.obsctl.kernel

import java.io.{InputStream, IOException, OutputStream}
import java.net.{InetAddress, Socket, SocketAddress, SocketOption}
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.security.cert.{CertificateException, X509Certificate}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.function.BiFunction
import javax.net.ssl.{
  HandshakeCompletedListener,
  KeyManager,
  SSLContext,
  SSLContextSpi,
  SSLEngine,
  SSLEngineResult,
  SSLException,
  SSLHandshakeException,
  SSLParameters,
  SSLPeerUnverifiedException,
  SSLServerSocketFactory,
  SSLSession,
  SSLSessionContext,
  SSLSocket,
  SSLSocketFactory,
  TrustManager,
}
import scala.jdk.CollectionConverters.EnumerationHasAsScala

/** Client context for a pinned relay.
  *
  * A resumed handshake omits the certificate, so JSSE does not call the trust manager. Sockets and engines drop
  * cached sessions when the handshake starts, then refuse the peer unless the supplier still pins it. Sessions
  * cached only when the socket or engine is created miss a ticket that is read afterwards.
  */
object ClientTls:
  def context(identity: Pkcs12Identity, trust: PinnedTrustManager): SSLContext =
    val delegate = SSLContext.getInstance("TLS")
    delegate.init(identity.keyManagers, Array[TrustManager](trust), SecureRandom())
    val spi = Spi(delegate = delegate, trust = trust)
    Context(spi = spi, provider = delegate.getProvider)

  final private class Context(spi: Spi, provider: java.security.Provider) extends SSLContext(spi, provider, "TLS")

  final private class Spi(delegate: SSLContext, trust: PinnedTrustManager) extends SSLContextSpi:
    override def engineInit(
      keyManagers:   Array[KeyManager],
      trustManagers: Array[TrustManager],
      random:        SecureRandom,
    ): Unit =
      delegate.init(keyManagers, trustManagers, random)

    override def engineGetSocketFactory: SSLSocketFactory = Sockets(context = delegate, trust = trust)

    override def engineGetServerSocketFactory: SSLServerSocketFactory = delegate.getServerSocketFactory

    override def engineCreateSSLEngine(): SSLEngine =
      PinnedEngine(delegate = delegate.createSSLEngine(), context = delegate, trust = trust)

    override def engineCreateSSLEngine(host: String, port: Int): SSLEngine =
      PinnedEngine(delegate = delegate.createSSLEngine(host, port), context = delegate, trust = trust)

    override def engineGetClientSessionContext: SSLSessionContext = delegate.getClientSessionContext

    override def engineGetServerSessionContext: SSLSessionContext = delegate.getServerSessionContext

    /** Delegates so a parameter query never opens a socket and never drops sessions as a side effect. */
    override def engineGetDefaultSSLParameters: SSLParameters = delegate.getDefaultSSLParameters

    override def engineGetSupportedSSLParameters: SSLParameters = delegate.getSupportedSSLParameters

  final private class Sockets(context: SSLContext, trust: PinnedTrustManager) extends SSLSocketFactory:
    private val inner: SSLSocketFactory = context.getSocketFactory

    override def getDefaultCipherSuites: Array[String] = inner.getDefaultCipherSuites

    override def getSupportedCipherSuites: Array[String] = inner.getSupportedCipherSuites

    override def createSocket(): Socket = withPinCheck(inner.createSocket())

    override def createSocket(host: String, port: Int): Socket =
      withPinCheck(inner.createSocket(host, port))

    override def createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
      withPinCheck(inner.createSocket(host, port, local, localPort))

    override def createSocket(host: InetAddress, port: Int): Socket =
      withPinCheck(inner.createSocket(host, port))

    override def createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
      withPinCheck(inner.createSocket(host, port, local, localPort))

    override def createSocket(tunnel: Socket, host: String, port: Int, autoClose: Boolean): Socket =
      withPinCheck(inner.createSocket(tunnel, host, port, autoClose))

    override def createSocket(tunnel: Socket, consumed: InputStream, autoClose: Boolean): Socket =
      withPinCheck(inner.createSocket(tunnel, consumed, autoClose))

    private def withPinCheck(socket: Socket): Socket =
      socket match
        case tls: SSLSocket => PinnedSocket(delegate = tls, context = context, trust = trust)
        case other          => throw IllegalStateException(s"expected an SSLSocket, got ${other.getClass.getName}")

  /** Checks the supplier's pins before any handshake or application data, including a resumed session. */
  final private class PinnedSocket(delegate: SSLSocket, context: SSLContext, trust: PinnedTrustManager)
      extends SSLSocket:
    private val handshakeLock      = Object()
    private val handshakeAttempted = AtomicBoolean(false)
    private val checkingPin        = AtomicBoolean(false)
    private val pinAccepted        = AtomicBoolean(false)
    private val guardedInput       = AtomicReference(Option.empty[InputStream])
    private val guardedOutput      = AtomicReference(Option.empty[OutputStream])

    override def startHandshake(): Unit = guardedHandshake()

    /** `getSession` does not throw. A failed check must not be retried from here or a resume looks successful. */
    override def getSession: SSLSession =
      if !pinAccepted.get() && !handshakeAttempted.get() && !delegate.isClosed then
        try guardedHandshake()
        catch case _: IOException => ()
      delegate.getSession

    override def getInputStream: InputStream =
      cachedStream(guardedInput)(GuardedInput(inner = delegate.getInputStream))

    override def getOutputStream: OutputStream =
      cachedStream(guardedOutput)(GuardedOutput(inner = delegate.getOutputStream))

    override def connect(endpoint: SocketAddress): Unit = delegate.connect(endpoint)

    override def connect(endpoint: SocketAddress, timeout: Int): Unit = delegate.connect(endpoint, timeout)

    override def bind(bindpoint: SocketAddress): Unit = delegate.bind(bindpoint)

    override def getInetAddress: InetAddress = delegate.getInetAddress

    override def getLocalAddress: InetAddress = delegate.getLocalAddress

    override def getPort: Int = delegate.getPort

    override def getLocalPort: Int = delegate.getLocalPort

    override def getRemoteSocketAddress: SocketAddress = delegate.getRemoteSocketAddress

    override def getLocalSocketAddress: SocketAddress = delegate.getLocalSocketAddress

    override def setTcpNoDelay(on: Boolean): Unit = delegate.setTcpNoDelay(on)

    override def getTcpNoDelay: Boolean = delegate.getTcpNoDelay

    override def setSoLinger(on: Boolean, linger: Int): Unit = delegate.setSoLinger(on, linger)

    override def getSoLinger: Int = delegate.getSoLinger

    override def setSoTimeout(timeout: Int): Unit = delegate.setSoTimeout(timeout)

    override def getSoTimeout: Int = delegate.getSoTimeout

    override def setSendBufferSize(size: Int): Unit = delegate.setSendBufferSize(size)

    override def getSendBufferSize: Int = delegate.getSendBufferSize

    override def setReceiveBufferSize(size: Int): Unit = delegate.setReceiveBufferSize(size)

    override def getReceiveBufferSize: Int = delegate.getReceiveBufferSize

    override def setKeepAlive(on: Boolean): Unit = delegate.setKeepAlive(on)

    override def getKeepAlive: Boolean = delegate.getKeepAlive

    override def close(): Unit = delegate.close()

    override def shutdownInput(): Unit = delegate.shutdownInput()

    override def shutdownOutput(): Unit = delegate.shutdownOutput()

    override def isConnected: Boolean = delegate.isConnected

    override def isBound: Boolean = delegate.isBound

    override def isClosed: Boolean = delegate.isClosed

    override def isInputShutdown: Boolean = delegate.isInputShutdown

    override def isOutputShutdown: Boolean = delegate.isOutputShutdown

    override def setOption[T](name: SocketOption[T], value: T): Socket =
      val _ = delegate.setOption(name, value)
      this

    override def getOption[T](name: SocketOption[T]): T = delegate.getOption(name)

    override def supportedOptions: java.util.Set[SocketOption[?]] = delegate.supportedOptions

    override def toString: String = delegate.toString

    override def getSupportedCipherSuites: Array[String] = delegate.getSupportedCipherSuites

    override def getEnabledCipherSuites: Array[String] = delegate.getEnabledCipherSuites

    override def setEnabledCipherSuites(suites: Array[String]): Unit = delegate.setEnabledCipherSuites(suites)

    override def getSupportedProtocols: Array[String] = delegate.getSupportedProtocols

    override def getEnabledProtocols: Array[String] = delegate.getEnabledProtocols

    override def setEnabledProtocols(protocols: Array[String]): Unit = delegate.setEnabledProtocols(protocols)

    override def getHandshakeSession: SSLSession = delegate.getHandshakeSession

    override def addHandshakeCompletedListener(listener: HandshakeCompletedListener): Unit =
      delegate.addHandshakeCompletedListener(listener)

    override def removeHandshakeCompletedListener(listener: HandshakeCompletedListener): Unit =
      delegate.removeHandshakeCompletedListener(listener)

    override def setUseClientMode(mode: Boolean): Unit = delegate.setUseClientMode(mode)

    override def getUseClientMode: Boolean = delegate.getUseClientMode

    override def setNeedClientAuth(need: Boolean): Unit = delegate.setNeedClientAuth(need)

    override def getNeedClientAuth: Boolean = delegate.getNeedClientAuth

    override def setWantClientAuth(want: Boolean): Unit = delegate.setWantClientAuth(want)

    override def getWantClientAuth: Boolean = delegate.getWantClientAuth

    override def setEnableSessionCreation(flag: Boolean): Unit = delegate.setEnableSessionCreation(flag)

    override def getEnableSessionCreation: Boolean = delegate.getEnableSessionCreation

    /** The base socket drops endpoint identification and server names. `HttpsURLConnection` sets both. */
    override def getSSLParameters: SSLParameters = delegate.getSSLParameters

    override def setSSLParameters(params: SSLParameters): Unit = delegate.setSSLParameters(params)

    override def getApplicationProtocol: String = delegate.getApplicationProtocol

    override def getHandshakeApplicationProtocol: String = delegate.getHandshakeApplicationProtocol

    override def setHandshakeApplicationProtocolSelector(selector: BiFunction[
      SSLSocket,
      java.util.List[String],
      String,
    ]): Unit =
      delegate.setHandshakeApplicationProtocolSelector(selector)

    override def getHandshakeApplicationProtocolSelector: BiFunction[SSLSocket, java.util.List[String], String] =
      delegate.getHandshakeApplicationProtocolSelector

    private def cachedStream[A](cached: AtomicReference[Option[A]])(open: => A): A =
      cached.get() match
        case Some(existing) => existing
        case None           =>
          val created = open
          if cached.compareAndSet(None, Some(created)) then created else cached.get().getOrElse(created)

    /** A callback on this thread must not start a second handshake before the pin check has finished. */
    private def guardedHandshake(): Unit =
      if !pinAccepted.get() then
        handshakeLock.synchronized {
          if !pinAccepted.get() then
            if checkingPin.get() then throw SSLHandshakeException("the server pin is still being checked")
            checkingPin.set(true)
            try
              handshakeAttempted.set(true)
              // The ticket may have been read after this socket was created. Drop it before ClientHello.
              forgetResumableSessions(context)
              delegate.startHandshake()
              refuseRemovedPin()
              pinAccepted.set(true)
            finally checkingPin.set(false)
        }

    /** Resumption skips the trust manager. The cached peer certificate is checked against the supplier instead. */
    private def refuseRemovedPin(): Unit =
      peerCertificates() match
        case Some(chain) =>
          try trust.checkServerTrusted(chain, "UNKNOWN", delegate)
          catch
            case error: CertificateException =>
              closeQuietly()
              throw SSLHandshakeException(pinRefusal(error), error)
        case None =>
          closeQuietly()
          throw SSLHandshakeException("the server presented no certificate")

    private def peerCertificates(): Option[Array[X509Certificate]] = ClientTls.peerCertificates(delegate.getSession)

    /** Closing can fail after the peer is already refused. That failure must not replace the pin error. */
    private def closeQuietly(): Unit =
      try delegate.close()
      catch case _: IOException => ()

    final private class GuardedInput(inner: InputStream) extends InputStream:
      override def read(): Int =
        guardedHandshake()
        inner.read()

      override def read(buffer: Array[Byte], offset: Int, length: Int): Int =
        guardedHandshake()
        inner.read(buffer, offset, length)

      override def close(): Unit = inner.close()

    final private class GuardedOutput(inner: OutputStream) extends OutputStream:
      override def write(byte: Int): Unit =
        guardedHandshake()
        inner.write(byte)

      override def write(buffer: Array[Byte], offset: Int, length: Int): Unit =
        guardedHandshake()
        inner.write(buffer, offset, length)

      override def flush(): Unit =
        guardedHandshake()
        inner.flush()

      override def close(): Unit = inner.close()

  /** JDK `HttpClient` handshakes with an engine. A ticket read after `createSSLEngine` must not skip the pin. */
  final private class PinnedEngine(delegate: SSLEngine, context: SSLContext, trust: PinnedTrustManager)
      extends SSLEngine(delegate.getPeerHost, delegate.getPeerPort):
    private val handshakeLock  = Object()
    private val ticketsDropped = AtomicBoolean(false)
    private val checkingPin    = AtomicBoolean(false)
    private val pinAccepted    = AtomicBoolean(false)

    override def getPeerHost: String = delegate.getPeerHost

    override def getPeerPort: Int = delegate.getPeerPort

    override def wrap(srcs: Array[ByteBuffer], offset: Int, length: Int, dst: ByteBuffer): SSLEngineResult =
      dropTicketsBeforeHello()
      refuseBeforeApplicationData(srcs, offset, length)
      val start        = dst.position
      val engineResult = delegate.wrap(srcs, offset, length, dst)
      try
        acceptFinished(engineResult)
        engineResult
      catch
        case error: SSLHandshakeException =>
          val _ = dst.position(start)
          throw error

    override def unwrap(src: ByteBuffer, dsts: Array[ByteBuffer], offset: Int, length: Int): SSLEngineResult =
      dropTicketsBeforeHello()
      val starts       = dstPositions(dsts, offset, length)
      val engineResult = delegate.unwrap(src, dsts, offset, length)
      try
        acceptFinished(engineResult)
        engineResult
      catch
        case error: SSLHandshakeException =>
          restorePositions(dsts, offset, starts)
          throw error

    override def getDelegatedTask: Runnable = delegate.getDelegatedTask

    override def closeInbound(): Unit = delegate.closeInbound()

    override def isInboundDone: Boolean = delegate.isInboundDone

    override def closeOutbound(): Unit = delegate.closeOutbound()

    override def isOutboundDone: Boolean = delegate.isOutboundDone

    override def getSupportedCipherSuites: Array[String] = delegate.getSupportedCipherSuites

    override def getEnabledCipherSuites: Array[String] = delegate.getEnabledCipherSuites

    override def setEnabledCipherSuites(suites: Array[String]): Unit = delegate.setEnabledCipherSuites(suites)

    override def getSupportedProtocols: Array[String] = delegate.getSupportedProtocols

    override def getEnabledProtocols: Array[String] = delegate.getEnabledProtocols

    override def setEnabledProtocols(protocols: Array[String]): Unit = delegate.setEnabledProtocols(protocols)

    override def getSession: SSLSession = delegate.getSession

    override def getHandshakeSession: SSLSession = delegate.getHandshakeSession

    override def beginHandshake(): Unit =
      dropTicketsBeforeHello()
      delegate.beginHandshake()

    override def getHandshakeStatus: SSLEngineResult.HandshakeStatus = delegate.getHandshakeStatus

    override def setUseClientMode(mode: Boolean): Unit = delegate.setUseClientMode(mode)

    override def getUseClientMode: Boolean = delegate.getUseClientMode

    override def setNeedClientAuth(need: Boolean): Unit = delegate.setNeedClientAuth(need)

    override def getNeedClientAuth: Boolean = delegate.getNeedClientAuth

    override def setWantClientAuth(want: Boolean): Unit = delegate.setWantClientAuth(want)

    override def getWantClientAuth: Boolean = delegate.getWantClientAuth

    override def setEnableSessionCreation(flag: Boolean): Unit = delegate.setEnableSessionCreation(flag)

    override def getEnableSessionCreation: Boolean = delegate.getEnableSessionCreation

    /** The base engine drops endpoint identification and server names. `HttpClient` sets both. */
    override def getSSLParameters: SSLParameters = delegate.getSSLParameters

    override def setSSLParameters(params: SSLParameters): Unit = delegate.setSSLParameters(params)

    override def getApplicationProtocol: String = delegate.getApplicationProtocol

    override def getHandshakeApplicationProtocol: String = delegate.getHandshakeApplicationProtocol

    override def setHandshakeApplicationProtocolSelector(
      selector: BiFunction[SSLEngine, java.util.List[String], String]
    ): Unit =
      delegate.setHandshakeApplicationProtocolSelector(selector)

    override def getHandshakeApplicationProtocolSelector: BiFunction[SSLEngine, java.util.List[String], String] =
      delegate.getHandshakeApplicationProtocolSelector

    /** The ticket may have been read after `createSSLEngine` returned. Drop it before ClientHello. */
    private def dropTicketsBeforeHello(): Unit =
      if !ticketsDropped.get() then
        handshakeLock.synchronized {
          if !ticketsDropped.get() then
            forgetResumableSessions(context)
            ticketsDropped.set(true)
        }

    private def refuseBeforeApplicationData(srcs: Array[ByteBuffer], offset: Int, length: Int): Unit =
      if !pinAccepted.get() && applicationBytes(srcs, offset, length) > 0 && handshakeIdleWithPeer then checkPin()

    private def acceptFinished(result: SSLEngineResult): Unit =
      if result.getHandshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED || handshakeIdleWithPeer then checkPin()

    private def handshakeIdleWithPeer: Boolean =
      delegate.getHandshakeStatus == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING && peerCertificates().isDefined

    private def applicationBytes(srcs: Array[ByteBuffer], offset: Int, length: Int): Int =
      srcs.slice(offset, offset + length).iterator.map(_.remaining).sum

    /** A callback on this thread must not start a second pin check. */
    private def checkPin(): Unit =
      if !pinAccepted.get() then
        handshakeLock.synchronized {
          if !pinAccepted.get() then
            if checkingPin.get() then throw SSLHandshakeException("the server pin is still being checked")
            checkingPin.set(true)
            try
              refuseRemovedPin()
              pinAccepted.set(true)
            finally checkingPin.set(false)
        }

    /** Resumption skips the trust manager. The cached peer certificate is checked against the supplier instead. */
    private def refuseRemovedPin(): Unit =
      peerCertificates() match
        case Some(chain) =>
          try trust.checkServerTrusted(chain, "UNKNOWN", delegate)
          catch
            case error: CertificateException =>
              closeQuietly()
              throw SSLHandshakeException(pinRefusal(error), error)
        case None =>
          closeQuietly()
          throw SSLHandshakeException("the server presented no certificate")

    private def peerCertificates(): Option[Array[X509Certificate]] = ClientTls.peerCertificates(delegate.getSession)

    /** Closing can fail after the peer is already refused. That failure must not replace the pin error. */
    private def closeQuietly(): Unit =
      delegate.closeOutbound()
      try delegate.closeInbound()
      catch case _: SSLException => ()

    private def dstPositions(dsts: Array[ByteBuffer], offset: Int, length: Int): Array[Int] =
      dsts.slice(offset, offset + length).map(_.position)

    private def restorePositions(dsts: Array[ByteBuffer], offset: Int, positions: Array[Int]): Unit =
      positions.zipWithIndex.foreach { (position, index) =>
        val _ = dsts(offset + index).position(position)
      }

  private def peerCertificates(session: SSLSession): Option[Array[X509Certificate]] =
    val presented =
      try Option(session.getPeerCertificates)
      catch case _: SSLPeerUnverifiedException => None
    presented.flatMap { certificates =>
      val chain = certificates.collect { case certificate: X509Certificate => certificate }
      if chain.nonEmpty && chain.length == certificates.length then Some(chain) else None
    }

  private def pinRefusal(error: CertificateException): String =
    Option(error.getMessage).getOrElse("the server certificate is not pinned")

  /** `invalidate` marks the session and its TLS 1.3 ticket children not rejoinable, including the host-port entry. */
  private def forgetResumableSessions(context: SSLContext): Unit =
    Option(context.getClientSessionContext).foreach { sessions =>
      Option(sessions.getIds).foreach { ids =>
        ids.asScala.foreach { id =>
          Option(sessions.getSession(id)).foreach(_.invalidate())
        }
      }
    }
