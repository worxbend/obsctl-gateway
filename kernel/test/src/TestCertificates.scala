package com.worxbend.obsctl.kernel

import java.nio.file.{Files, Path}

/** The fixed identities under `testkit/resources/certs`, created by T3.1. Kernel does not depend on testkit. */
object TestCertificates:
  def file(name: String): Path =
    val relative = Path.of("testkit", "resources", "certs", name)
    Iterator
      .iterate(Path.of("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .map(_.resolve(relative))
      .find(Files.isRegularFile(_))
      .getOrElse(throw IllegalStateException(s"test certificate $name is not under testkit/resources/certs"))
