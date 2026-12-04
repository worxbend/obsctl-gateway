package com.worxbend.obsctl.relay.domain

/** The socket of one client on a client door. */
trait ClientConnection:
  def send(frame: String): Unit

  /** Returns at once; the socket may take up to the write timeout to close (F19). */
  def close(code: Int, reason: String): Unit

  /** Identified has been sent, so this socket no longer counts as a pending handshake (SPEC 4.2 rule 7). */
  def identified(): Unit
