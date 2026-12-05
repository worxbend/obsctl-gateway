package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.kernel.Sensitive
import java.nio.file.{Files, Path}
import java.security.cert.X509Certificate
import java.security.{KeyStore, SecureRandom}
import javax.net.ssl.{KeyManager, KeyManagerFactory, SSLContext, TrustManager, X509ExtendedTrustManager}
import scala.util.Using
import scala.util.control.NonFatal

/** One `SSLContext` per relay-certificate probe.
  *
  * JSSE skips the trust manager when it resumes a session, so a reused context can keep reporting certificate A
  * after the edge has started presenting certificate B.
  */
object ProbeContext:
  def fresh(file: Path, password: Sensitive[String]): Either[String, SSLContext] =
    keyManagers(file = file, password = password).map { managers =>
      val context = SSLContext.getInstance("TLS")
      context.init(managers, Array[TrustManager](AcceptAny), SecureRandom())
      context
    }

  private def keyManagers(file: Path, password: Sensitive[String]): Either[String, Array[KeyManager]] =
    val chars = password.reveal.toCharArray
    try
      val store = KeyStore.getInstance("PKCS12")
      Using.resource(Files.newInputStream(file))(stream => store.load(stream, chars))
      val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
      factory.init(store, chars)
      Right(factory.getKeyManagers)
    catch case NonFatal(_) => Left(s"could not load the probe identity ${file.getFileName}")
    finally java.util.Arrays.fill(chars, '\u0000')

  /** Records the leaf. Trust is a different context: this one must not reject the certificate it is here to read. */
  private object AcceptAny extends X509ExtendedTrustManager:
    override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()

    override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()

    override def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: java.net.Socket): Unit =
      ()

    override def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: java.net.Socket): Unit =
      ()

    override def checkClientTrusted(chain: Array[X509Certificate], authType: String, engine: javax.net.ssl.SSLEngine)
      : Unit = ()

    override def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: javax.net.ssl.SSLEngine)
      : Unit = ()

    override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
