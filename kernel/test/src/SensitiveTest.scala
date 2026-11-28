package com.worxbend.obsctl.kernel

import wvlet.uni.test.*
import wvlet.uni.weaver.Weaver

final case class Holder(name: String, password: Sensitive[String]) derives Weaver

class SensitiveTest extends UniTest:
  private val secret = "supersecretpassword"

  test("toString does not print the value") {
    Sensitive(secret).toString shouldNotContain secret
  }

  test("string interpolation does not print the value") {
    s"password=${Sensitive(secret)}" shouldNotContain secret
  }

  test("a case class holding it does not print the value") {
    Holder(name = "relay", password = Sensitive(secret)).toString shouldNotContain secret
  }

  test("JSON written from a case class holding it does not contain the value") {
    Weaver.toJson(Holder(name = "relay", password = Sensitive(secret))) shouldNotContain secret
  }

  test("reveal returns the value") {
    Sensitive(secret).reveal shouldBe secret
  }

  test("JSON read into it keeps the value") {
    Weaver.fromJson[Holder]("""{"name":"relay","password":"supersecretpassword"}""").password.reveal shouldBe secret
  }
