package com.worxbend.obsctl.relay.domain

import wvlet.uni.test.*

class AddressBlockTest extends UniTest:
  private def block(text: String): AddressBlock =
    AddressBlock.parse(text = text).getOrElse(throw AssertionError(s"not a block: $text"))

  test("an empty allow-list allows every caller, including one with no address") {
    AddressBlock.allows(caller = "direct", blocks = Seq.empty) shouldBe true
    AddressBlock.allows(caller = "192.0.2.1", blocks = Seq.empty) shouldBe true
  }

  test("a non-empty allow-list admits only addresses inside a block") {
    val allowed = Seq(block(text = "192.0.2.0/24"))
    AddressBlock.allows(caller = "direct", blocks = allowed) shouldBe false
    AddressBlock.allows(caller = "not-an-ip", blocks = allowed) shouldBe false
    AddressBlock.allows(caller = "198.51.100.1", blocks = allowed) shouldBe false
    AddressBlock.allows(caller = "192.0.3.0", blocks = allowed) shouldBe false
    Seq("192.0.2.0", "192.0.2.30", "192.0.2.255").foreach { address =>
      AddressBlock.allows(caller = address, blocks = allowed) shouldBe true
    }
  }

  test("an IPv6 block does not admit an IPv4 address, and a /0 admits only its own family") {
    val v6    = block(text = "2001:db8::/32")
    val v4Any = block(text = "0.0.0.0/0")
    AddressBlock.allows(caller = "2001:db8::1", blocks = Seq(v6)) shouldBe true
    AddressBlock.allows(caller = "2001:db9::1", blocks = Seq(v6)) shouldBe false
    AddressBlock.allows(caller = "192.0.2.1", blocks = Seq(v6)) shouldBe false
    AddressBlock.allows(caller = "192.0.2.1", blocks = Seq(v4Any)) shouldBe true
    AddressBlock.allows(caller = "2001:db8::1", blocks = Seq(v4Any)) shouldBe false
    AddressBlock.allows(caller = "192.0.2.1", blocks = Seq(v6, v4Any)) shouldBe true
  }
