package com.worxbend.obsctl.kernel

import java.io.IOException
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.{NoSuchFileException, Path}
import scala.jdk.CollectionConverters.SetHasAsScala

/** Octal 077 must be clear. Owner execute is outside that mask. No POSIX view fails closed. */
private[kernel] object OwnerOnlyFile:
  private val GroupOrOtherBits = 0x3f

  def secret(
    file: Path
  )(posixPermissions: Path => java.util.Set[PosixFilePermission]): Either[SecretError, Unit] =
    classify(file = file)(posixPermissions) match
      case Access.OwnerOnly          => Right(())
      case Access.Missing            => Left(SecretError.FileMissing(file = file))
      case Access.Unreadable(reason) => Left(SecretError.FileUnreadable(file = file, reason = reason))
      case Access.GroupOrOther       => Left(SecretError.GroupOrOther(file = file))

  def identity(
    file: Path
  )(posixPermissions: Path => java.util.Set[PosixFilePermission]): Either[IdentityError, Unit] =
    classify(file = file)(posixPermissions) match
      case Access.OwnerOnly                      => Right(())
      case Access.Missing | Access.Unreadable(_) => Left(IdentityError.Unreadable(file = file))
      case Access.GroupOrOther                   => Left(IdentityError.GroupOrOther(file = file))

  private def classify(file: Path)(posixPermissions: Path => java.util.Set[PosixFilePermission]): Access =
    try
      val mode = modeBits(posixPermissions(file))
      if (mode & GroupOrOtherBits) == 0 then Access.OwnerOnly else Access.GroupOrOther
    catch
      case _: NoSuchFileException           => Access.Missing
      case _: UnsupportedOperationException => Access.GroupOrOther
      case error: IOException               => Access.Unreadable(error.toString)

  private def modeBits(permissions: java.util.Set[PosixFilePermission]): Int =
    permissions.asScala.foldLeft(0) { (bits, permission) =>
      bits | PermissionBit.getOrElse(permission, GroupOrOtherBits)
    }

  private val PermissionBit: Map[PosixFilePermission, Int] = Map(
    PosixFilePermission.OWNER_READ     -> 0x100,
    PosixFilePermission.OWNER_WRITE    -> 0x80,
    PosixFilePermission.OWNER_EXECUTE  -> 0x40,
    PosixFilePermission.GROUP_READ     -> 0x20,
    PosixFilePermission.GROUP_WRITE    -> 0x10,
    PosixFilePermission.GROUP_EXECUTE  -> 0x8,
    PosixFilePermission.OTHERS_READ    -> 0x4,
    PosixFilePermission.OTHERS_WRITE   -> 0x2,
    PosixFilePermission.OTHERS_EXECUTE -> 0x1,
  )

  private enum Access:
    case OwnerOnly
    case Missing
    case Unreadable(reason: String)
    case GroupOrOther
