package com.worxbend.obsctl.relay.domain

/** One data channel from the agent: the OBS frames of one session (SPEC 4.3). */
trait DataChannel:
  /** May block while the agent does not read, for up to the write timeout (F19). */
  def send(frame: String): Unit

  /** Returns at once; the socket may take up to the write timeout to close (F19). */
  def close(code: Int, reason: String): Unit
