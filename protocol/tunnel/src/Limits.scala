package com.worxbend.obsctl.protocol.tunnel

import wvlet.uni.weaver.Weaver

/** The relay's `limits` the agent must follow, sent in `Welcome`: the heartbeat interval (rule 7 of SPEC 4.3), the
  * budget for opening a session, after which the relay has given up on it, and the largest message a data channel
  * carries.
  */
final case class Limits(
  pingIntervalMs:       Int,
  sessionOpenTimeoutMs: Int,
  maxMessageBytes:      Int,
) derives Weaver
