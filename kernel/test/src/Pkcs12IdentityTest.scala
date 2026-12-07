package com.worxbend.obsctl.kernel

import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.Comparator
import wvlet.uni.test.*

class Pkcs12IdentityTest extends UniTest:
  private val password = Sensitive("spike")

  test("an identity file at 0600 loads when the password is right") {
    withCopy(mode = "rw-------") { file =>
      Pkcs12Identity.load(file = file, password = password).isRight shouldBe true
    }
  }

  test("an identity file at 0400 loads when the password is right") {
    withCopy(mode = "r--------") { file =>
      Pkcs12Identity.load(file = file, password = password).isRight shouldBe true
    }
  }

  test("an identity file at 0644 is refused before the store is parsed and names the path, not the password") {
    withText(mode = "rw-r--r--") { file =>
      val error = Pkcs12Identity.load(file = file, password = password)
      error shouldBe Left(IdentityError.GroupOrOther(file = file))
      error.left.foreach { failure =>
        failure.message shouldContain file.toString
        failure.message shouldNotContain password.reveal
        failure.message shouldNotContain "PKCS#12"
      }
    }
  }

  test("an identity file without a POSIX view fails closed and the message names the path, not the password") {
    val file  = Path.of("agent.p12")
    val error = OwnerOnlyFile.identity(file = file)(_ => throw UnsupportedOperationException(password.reveal))
    error shouldBe Left(IdentityError.GroupOrOther(file = file))
    error.left.foreach { failure =>
      failure.message shouldContain file.toString
      failure.message shouldNotContain password.reveal
      failure.message shouldNotContain "UnsupportedOperationException"
    }
  }

  private def withCopy[A](mode: String)(body: Path => A): A =
    val directory = Files.createTempDirectory("identity-mode")
    val file      = directory.resolve("agent.p12")
    try
      val _ = Files.copy(TestCertificates.file(name = "agent.p12"), file, StandardCopyOption.REPLACE_EXISTING)
      setMode(file = file, mode = mode)
      body(file)
    finally deleteTree(directory)

  private def withText[A](mode: String)(body: Path => A): A =
    val directory = Files.createTempDirectory("identity-mode")
    val file      = directory.resolve("agent.p12")
    try
      val _ = Files.writeString(file, password.reveal)
      setMode(file = file, mode = mode)
      body(file)
    finally deleteTree(directory)

  private def setMode(file: Path, mode: String): Unit =
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode)): Unit

  private def deleteTree(directory: Path): Unit =
    Files.walk(directory).sorted(Comparator.reverseOrder()).forEach(path => Files.delete(path))
