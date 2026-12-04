package com.worxbend.obsctl.agent.domain

import com.worxbend.obsctl.kernel.CertificateFingerprint

/** The relay certificates the agent trusts right now (SPEC 4.5). `offer` applies rule 6 and returns the set still held. */
trait RelayPins:
  def current: Set[CertificateFingerprint]

  def offer(
    offered: Set[CertificateFingerprint],
    connection: Option[CertificateFingerprint],
  ): Set[CertificateFingerprint]

  /** Follows `trust.yml` while the agent is running. */
  def start(): Unit

  def stop(): Unit
