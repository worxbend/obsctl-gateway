package com.worxbend.obsctl.e2e

import wvlet.uni.test.*

/** `OBSCTL_STACK_ADDRESS` is parsed with no Docker and no listeners. */
class EdgeAddressTest extends UniTest:
  test("host:tlsPort is an edge with no plain port") {
    EdgeAddress.parse(text = "127.0.0.1:8443") shouldBe
      Right(EdgeAddress(host = "127.0.0.1", tlsPort = 8443, plainPort = None))
  }

  test("host:tlsPort:plainPort keeps the plain port") {
    EdgeAddress.parse(text = "edge.test:443:4455") shouldBe
      Right(EdgeAddress(host = "edge.test", tlsPort = 443, plainPort = Some(4455)))
  }

  test("an absent address starts a local stack") {
    EdgeAddress.from(environment = Map.empty) shouldBe Right(None)
  }

  test("a blank address is refused") {
    EdgeAddress.from(environment = Map(EdgeAddress.Variable -> "  ")) match
      case Left(message) => message shouldContain "blank"
      case Right(value)  => fail(s"blank address parsed as $value")
  }

  test("port 0 is refused") {
    EdgeAddress.parse(text = "127.0.0.1:0").isLeft shouldBe true
  }

  test("a port above 65535 is refused") {
    EdgeAddress.parse(text = "127.0.0.1:65536").isLeft shouldBe true
  }

  test("an extra colon is refused") {
    EdgeAddress.parse(text = "127.0.0.1:443:4455:9").isLeft shouldBe true
  }

  test("an IPv6 host is refused") {
    EdgeAddress.parse(text = "[::1]:443").isLeft shouldBe true
  }
