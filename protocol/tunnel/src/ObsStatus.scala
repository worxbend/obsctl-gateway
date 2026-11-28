package com.worxbend.obsctl.protocol.tunnel

import wvlet.uni.weaver.Weaver

/** What the agent last saw of OBS. The versions are absent while OBS has never been reached. */
final case class ObsStatus(
  reachable:           Boolean,
  obsStudioVersion:    Option[String],
  obsWebSocketVersion: Option[String],
  rpcVersion:          Option[Int],
) derives Weaver
