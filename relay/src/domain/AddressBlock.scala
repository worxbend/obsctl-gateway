package com.worxbend.obsctl.relay.domain

import java.net.InetAddress

/** A CIDR block of `allowed_addresses`, as `192.0.2.0/24` or `2001:db8::/32`. */
final case class AddressBlock private (network: InetAddress, prefixLength: Int):
  def text: String = s"${network.getHostAddress}/$prefixLength"

object AddressBlock:
  private val Notation = "([^/]+)/([0-9]{1,3})".r

  /** Accepts address literals only, so that loading a configuration never waits for a name lookup. */
  def parse(text: String): Option[AddressBlock] = text match
    case Notation(address, prefix) =>
      literal(address).map(network => AddressBlock(network = network, prefixLength = prefix.toInt)).filter(fits)
    case _ => None

  private def literal(address: String): Option[InetAddress] =
    try Some(InetAddress.ofLiteral(address))
    catch case _: IllegalArgumentException => None

  private def fits(block: AddressBlock): Boolean = block.prefixLength <= block.network.getAddress.length * 8
