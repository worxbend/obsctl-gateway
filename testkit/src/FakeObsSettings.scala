package com.worxbend.obsctl.testkit

import com.worxbend.obsctl.kernel.Sensitive

/** How a [[FakeObsServer]] presents itself. `port` 0 binds a free port; a restart passes the port it had. `replies`
  * answers requests by `requestType`; `GetVersion` is always answered from the versions here.
  */
final case class FakeObsSettings(
  password:            Option[Sensitive[String]],
  obsStudioVersion:    String,
  obsWebSocketVersion: String,
  replies:             Map[String, FakeObsReply],
  port:                Int,
)

object FakeObsSettings:
  /** OBS 31.1 ships obs-websocket 5.6, above what SceneDeck requires (F3: OBS >= 30.2, obs-websocket ^5.5). */
  val noPassword: FakeObsSettings = FakeObsSettings(
    password            = None,
    obsStudioVersion    = "31.1.2",
    obsWebSocketVersion = "5.6.3",
    replies             = Map.empty,
    port                = 0,
  )

  def withPassword(password: Sensitive[String]): FakeObsSettings = noPassword.copy(password = Some(password))
