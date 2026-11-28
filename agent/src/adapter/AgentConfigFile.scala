package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.kernel.{CertificateFingerprint, Sensitive}
import com.worxbend.obsctl.kernel.ConfigFile.given
import java.nio.file.Path
import wvlet.uni.weaver.Weaver

// The shape of the agent's `config.yml`: field names are its keys, and a default value is the default of SPEC 4.5.
// Every list is a `Seq`, because the loader checks the elements of a `Seq` but not of a `Set`. Defaults are how the
// loader learns that a key may be absent, which overrides the house rule against default arguments. A `Path` or a
// `*_env` key has no default: the loader resolves only what the file says, so a default path would not be relative to
// the file, and a default variable name would be taken for the secret itself.

final case class AgentConfigFile(gateway: GatewaySection, identity: IdentitySection, obs: ObsSection) derives Weaver

final case class GatewaySection(host: String, port: Int = 443, certificates: Seq[CertificateFingerprint])
    derives Weaver

final case class IdentitySection(file: Path, password_file: Sensitive[String]) derives Weaver

final case class ObsSection(url: String = "ws://127.0.0.1:4455", password_env: Sensitive[String]) derives Weaver
