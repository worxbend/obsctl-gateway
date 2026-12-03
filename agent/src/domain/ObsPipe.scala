package com.worxbend.obsctl.agent.domain

/** One identified OBS connection. Frames pass unchanged and are text only, because OBS's JSON protocol has no binary
  * frames (SPEC 4.2 rule 6).
  */
trait ObsPipe:
  def negotiatedRpcVersion: Int

  def send(frame: String): Unit

  /** Bytes `send` has handed to the socket and OBS has not taken yet. */
  def queuedBytes: Long

  /** Ends the connection; the sink hears `code` at once. */
  def close(code: Int, reason: String): Unit
