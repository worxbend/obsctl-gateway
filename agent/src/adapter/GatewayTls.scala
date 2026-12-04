package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.kernel.{CertificateFingerprint, ClientTls, PinnedTrustManager, Pkcs12Identity}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import javax.net.ssl.SSLContext

/** The one default `SSLContext` for the process (F17).
  *
  * Uni's HTTP client keeps the default context from the first WebSocket connection, so this runs before that
  * connection. Later pin changes replace the supplier the trust manager already holds. The first identity is the one
  * the context presents.
  */
object GatewayTls:
  private val installed = AtomicBoolean(false)
  private val supplier  = AtomicReference[() => Set[CertificateFingerprint]](() => Set.empty)

  def install(identity: Pkcs12Identity, pins: () => Set[CertificateFingerprint]): Unit =
    supplier.set(pins)
    if installed.compareAndSet(false, true) then
      val context = ClientTls.context(identity = identity, trust = PinnedTrustManager(() => supplier.get().apply()))
      SSLContext.setDefault(context)
