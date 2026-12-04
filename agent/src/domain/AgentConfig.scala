package com.worxbend.obsctl.agent.domain

import com.worxbend.obsctl.kernel.{CertificateFingerprint, Sensitive}
import java.nio.file.Path

/** One validated snapshot of the agent's `config.yml` (SPEC 4.5). `directory` is where `trust.yml` sits. */
final case class AgentConfig(gateway: GatewayEndpoint, identity: AgentIdentity, obs: ObsEndpoint, directory: Path)

/** The relay's TLS door. `certificates` seeds `trust.yml` until the agent has stored a pin set of its own. */
final case class GatewayEndpoint(host: String, port: Int, certificates: Set[CertificateFingerprint])

/** The agent's certificate and private key (PKCS#12), presented on the TLS door. */
final case class AgentIdentity(file: Path, password: Sensitive[String])

/** The local OBS and its password, which never leaves this host (SPEC 5). */
final case class ObsEndpoint(url: String, password: Sensitive[String])
