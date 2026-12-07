package com.worxbend.obsctl.kernel

import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}

/** The fixed identities under `testkit/resources/certs`, created by T3.1. Kernel does not depend on testkit. */
object TestCertificates:
  private val OwnerOnly = PosixFilePermissions.fromString("rw-------")

  def file(name: String): Path =
    val relative = Path.of("testkit", "resources", "certs", name)
    val found    = Iterator
      .iterate(Path.of("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .map(_.resolve(relative))
      .find(Files.isRegularFile(_))
      .getOrElse(throw IllegalStateException(s"test certificate $name is not under testkit/resources/certs"))
    if name.endsWith(".p12") then Files.setPosixFilePermissions(found, OwnerOnly): Unit
    found
