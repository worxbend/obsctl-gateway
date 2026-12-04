package com.worxbend.obsctl.agent

import java.nio.file.{Files, Path}

/** The fixed identities under `testkit/resources/certs`. Agent tests do not see the kernel's copy of this finder. */
object TestCertificates:
  def file(name: String): Path =
    val relative = Path.of("testkit", "resources", "certs", name)
    Iterator
      .iterate(Path.of("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .map(_.resolve(relative))
      .find(Files.isRegularFile(_))
      .getOrElse(throw IllegalStateException(s"test certificate $name is not under testkit/resources/certs"))
