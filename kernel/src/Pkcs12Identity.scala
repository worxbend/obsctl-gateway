package com.worxbend.obsctl.kernel

import java.io.IOException
import java.nio.file.{Files, FileSystemException, Path}
import java.security.cert.CertificateException
import java.security.{KeyStore, KeyStoreException, UnrecoverableKeyException}
import java.util.{Arrays, Locale}
import javax.net.ssl.{KeyManager, KeyManagerFactory}
import scala.jdk.CollectionConverters.EnumerationHasAsScala
import scala.util.Using

/** Key managers from a PKCS#12 file. The password and the key bytes are not kept on this value. */
final class Pkcs12Identity private (managers: Array[KeyManager]):
  private[kernel] val keyManagers: Array[KeyManager] = managers.clone()

  override def toString: String = Pkcs12Identity.Redacted

enum IdentityError:
  case Unreadable(file: Path)
  case NotPkcs12(file: Path)
  case WrongPassword(file: Path)
  case NoPrivateKey(file: Path)
  case GroupOrOther(file: Path)

  def message: String = this match
    case Unreadable(file)    => s"cannot read identity file $file"
    case NotPkcs12(file)     => s"$file is not a PKCS#12 identity"
    case WrongPassword(file) => s"the password for identity file $file is wrong"
    case NoPrivateKey(file)  => s"$file has no private key"
    case GroupOrOther(file)  => s"identity file $file must not be readable or writable by group or other"

object Pkcs12Identity:
  private val Redacted = "Pkcs12Identity(<redacted>)"

  def load(file: Path, password: Sensitive[String]): Either[IdentityError, Pkcs12Identity] =
    val passwordChars = password.reveal.toCharArray
    try open(file = file, password = passwordChars)
    finally Arrays.fill(passwordChars, '\u0000')

  private def open(file: Path, password: Array[Char]): Either[IdentityError, Pkcs12Identity] =
    readStore(file = file, password = password).flatMap(store =>
      managers(file = file, keyStore = store, password = password)
    )

  private def readStore(file: Path, password: Array[Char]): Either[IdentityError, KeyStore] =
    OwnerOnlyFile
      .identity(file = file)(posixPermissions = path => Files.getPosixFilePermissions(path))
      .flatMap(_ => openStore(file = file, password = password))

  private def openStore(file: Path, password: Array[Char]): Either[IdentityError, KeyStore] =
    val keyStore = KeyStore.getInstance("PKCS12")
    try
      Using.resource(Files.newInputStream(file))(stream => keyStore.load(stream, password))
      Right(keyStore)
    catch
      case error: IOException if passwordWasRejected(error) => Left(IdentityError.WrongPassword(file = file))
      case _: FileSystemException                           => Left(IdentityError.Unreadable(file = file))
      case _: IOException                                   => Left(IdentityError.NotPkcs12(file = file))
      case _: CertificateException                          => Left(IdentityError.NotPkcs12(file = file))

  private def managers(
    file:     Path,
    keyStore: KeyStore,
    password: Array[Char],
  ): Either[IdentityError, Pkcs12Identity] =
    try
      if !hasPrivateKey(keyStore) then Left(IdentityError.NoPrivateKey(file = file))
      else
        val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
        factory.init(keyStore, password)
        Option(factory.getKeyManagers).filter(_.nonEmpty) match
          case Some(found) => Right(Pkcs12Identity(managers = found))
          case None        => Left(IdentityError.NoPrivateKey(file = file))
    catch
      case _: UnrecoverableKeyException => Left(IdentityError.WrongPassword(file = file))
      case _: KeyStoreException         => Left(IdentityError.NotPkcs12(file = file))

  private def hasPrivateKey(keyStore: KeyStore): Boolean =
    Option(keyStore.aliases).exists(_.asScala.exists(alias => keyStore.isKeyEntry(alias)))

  /** Classifies only. The JDK text can repeat the password, so it is never copied into the error. */
  private val MaxCauseDepth = 8

  private def passwordWasRejected(error: Throwable): Boolean =
    Iterator.iterate(error)(_.getCause).takeWhile(_ != null).take(MaxCauseDepth).exists {
      case _: UnrecoverableKeyException => true
      case other                        =>
        Option(other.getMessage).exists(_.toLowerCase(Locale.ROOT).contains("password"))
    }
