package com.worxbend.obsctl.protocol.tunnel

import com.worxbend.obsctl.protocol.tunnel.TunnelProtocol.*
import wvlet.uni.test.*

class TunnelProtocolTest extends UniTest:
  test("the protocol version is 1") {
    Version shouldBe 1
  }

  test("the routes are those of SPEC 4.3 and 4.4") {
    Seq(Routes.Client, Routes.Control, Routes.Data, Routes.Health) shouldBe
      Seq("/", "/agent/v1/control", "/agent/v1/data", "/healthz")
  }

  test("the headers are those of SPEC 4.3 and 4.4") {
    Seq(Headers.Session, Headers.ClientCert, Headers.ClientAddr) shouldBe
      Seq("X-Obsctl-Session", "X-Obsctl-Client-Cert", "X-Obsctl-Client-Addr")
  }
