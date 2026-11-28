package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.protocol.obs.PasswordVerifier
import java.time.Duration

/** One validated, immutable snapshot of `relay.yml` (SPEC 4.5). A reload builds a new one; nothing changes it. The
  * gateway password is kept only as the verifier derived from it with a salt made at load (SPEC 5).
  */
final case class RelayConfig(
  listen:           ListenConfig,
  password:         PasswordVerifier,
  trust:            TrustTable,
  allowedAddresses: Seq[AddressBlock],
  limits:           RelayLimits,
  lockout:          LockoutPolicy,
)

final case class ListenConfig(host: String, plain: PlainListener, tlsPort: Int)

final case class PlainListener(port: Int, isEnabled: Boolean)

final case class RelayLimits(
  maxSessions:          Int,
  maxPendingHandshakes: Int,
  maxMessageBytes:      Int,
  identifyTimeout:      Duration,
  sessionOpenTimeout:   Duration,
  pingInterval:         Duration,
  writeTimeout:         Duration,
  shutdownTimeout:      Duration,
)

/** After `failures` closes with 4009 from one address within `window`, its client upgrades get 429 for `duration`. */
final case class LockoutPolicy(failures: Int, window: Duration, duration: Duration)

/** Where components read the configuration, so that a reload can swap the snapshot under them. */
trait RelayConfigSource:
  def current: RelayConfig
