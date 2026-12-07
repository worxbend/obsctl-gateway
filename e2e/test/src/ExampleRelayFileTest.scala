package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.kernel.StopSignal
import com.worxbend.obsctl.relay.Main as RelayMain
import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import wvlet.uni.test.*

/** The committed example is what `obsctl-relay check` accepts. No Docker. */
class ExampleRelayFileTest extends UniTest:
  private val Password = "example-gateway-password"

  test("relay.example.yml passes obsctl-relay check and holds no password or private key") {
    val example =
      StackFiles.find(relative = Path.of("deploy", "relay.example.yml")).fold(problem => fail(problem), identity)
    val text = Files.readString(example)
    if text.contains("-----BEGIN") then fail("relay.example.yml contains a PEM block")
    if text.contains(Password) then fail("relay.example.yml contains the check password")
    val directory = Files.createTempDirectory("obsctl-example")
    try
      val config   = directory.resolve("relay.yml")
      val _        = Files.copy(example, config)
      val password = directory.resolve("gateway_password")
      val _        = Files.writeString(password, s"$Password\n")
      Files.setPosixFilePermissions(password, PosixFilePermissions.fromString("rw-------")): Unit
      val out  = ByteArrayOutputStream()
      val err  = ByteArrayOutputStream()
      val code = RelayMain.run(
        args        = Seq("check", "--config", config.toString),
        environment = Map.empty,
        out         = PrintStream(out, true, UTF_8),
        err         = PrintStream(err, true, UTF_8),
        stop        = StopSignal(),
      )
      code shouldBe 0
      err.toString(UTF_8) shouldBe ""
      out.toString(UTF_8) shouldContain "listen.host: 0.0.0.0"
    finally StackFiles.deleteTree(directory = directory)
  }
