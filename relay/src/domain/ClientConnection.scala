package com.worxbend.obsctl.relay.domain

/** The socket of one client on a client door. */
trait ClientConnection:
  def send(frame: String): Unit

  /** Returns at once; the socket may take up to the write timeout to close (F19). */
  def close(code: Int, reason: String): Unit
