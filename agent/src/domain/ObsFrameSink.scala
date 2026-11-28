package com.worxbend.obsctl.agent.domain

/** Receives what one OBS connection delivers after Identified, in order, on that connection's own thread. Frames can
  * arrive before `open` has returned, so the owner of the sink buffers until it can forward them.
  */
trait ObsFrameSink:
  def received(frame: String): Unit

  /** Called once, whichever side closed. OBS's close code arrives unchanged; 1006 means the connection dropped without
    * a close frame (SPEC 4.2 rule 8).
    */
  def closed(code: Int, reason: String): Unit
