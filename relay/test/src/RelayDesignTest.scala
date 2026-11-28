package com.worxbend.obsctl.relay

import com.worxbend.obsctl.relay.RelayConfigFixture.{
  digest,
  fingerprint,
  load,
  AgentText,
  ExampleYaml,
  GatewayText,
  LaptopText,
}
import com.worxbend.obsctl.relay.domain.{CallerRole, RelayConfig, RelayConfigSource, TrustRegistry}
import java.util.concurrent.atomic.AtomicReference
import wvlet.uni.design.Design
import wvlet.uni.test.*

class RelayDesignTest extends UniTest:
  /** Stands in for the reloading source of T3.4. */
  final private class SwappableSource(initial: RelayConfig) extends RelayConfigSource:
    private val snapshot              = AtomicReference(initial)
    def current: RelayConfig          = snapshot.get()
    def swap(next: RelayConfig): Unit = snapshot.set(next)

  test("the design's TrustRegistry answers client, agent or none") {
    val roles = RelayDesign.of(config = load(yaml = ExampleYaml)).run { (trust: TrustRegistry) =>
      Seq(AgentText, LaptopText, GatewayText, digest(start = "dead")).map(text => trust.roleOf(fingerprint(text)))
    }
    roles shouldBe Seq(Some(CallerRole.Agent), Some(CallerRole.Client(name = "laptop")), None, None)
  }

  test("the design's TrustRegistry reads the snapshot current at each call") {
    val source    = SwappableSource(initial = load(yaml = ExampleYaml))
    val swappable = Design.newDesign.bindInstance[RelayConfigSource](source)
    (RelayDesign.of(config = load(yaml = ExampleYaml)) + swappable).run { (trust: TrustRegistry) =>
      trust.roleOf(fingerprint(LaptopText)) shouldBe Some(CallerRole.Client(name = "laptop"))
      source.swap(next = load(yaml = ExampleYaml.replace(s"[ \"$LaptopText\" ]", "[]")))
      trust.roleOf(fingerprint(LaptopText)) shouldBe None
    }
  }
