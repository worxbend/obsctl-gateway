package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.kernel.Sensitive
import java.nio.file.{Files, Path}
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Arrays
import scala.jdk.CollectionConverters.EnumerationHasAsScala
import scala.util.Using
import scala.util.control.NonFatal

/** The public certificate inside a PKCS#12 identity, for the expiry warning (R11). The password is wiped and never
  * copied into a message: JDK text can repeat it.
  */
object IdentityCertificate:
  def read(file: Path, password: Sensitive[String]): Option[X509Certificate] =
    val passwordChars = password.reveal.toCharArray
    try load(file = file, password = passwordChars)
    finally Arrays.fill(passwordChars, '\u0000')

  private def load(file: Path, password: Array[Char]): Option[X509Certificate] =
    try
      val keyStore = KeyStore.getInstance("PKCS12")
      Using.resource(Files.newInputStream(file))(stream => keyStore.load(stream, password))
      certificate(keyStore)
    catch case NonFatal(_) => None

  private def certificate(keyStore: KeyStore): Option[X509Certificate] =
    val aliases = Option(keyStore.aliases).map(_.asScala.toList).getOrElse(Nil)
    aliases.find(alias => keyStore.isKeyEntry(alias)).flatMap { alias =>
      Option(keyStore.getCertificate(alias)).collect { case certificate: X509Certificate => certificate }
    }
