package com.worxbend.obsctl.agent

import com.worxbend.obsctl.agent.AgentConfigFixture.{config, ObsPassword}
import com.worxbend.obsctl.agent.adapter.UniObsConnector
import com.worxbend.obsctl.agent.application.ReconnectSchedule
import com.worxbend.obsctl.agent.domain.{GatewayDialer, ObsConnector}
import com.worxbend.obsctl.kernel.Sensitive
import scala.concurrent.duration.DurationInt
import wvlet.uni.design.Design

/** The agent's design for component tests, with OBS at `obsUrl`. The OBS timeout is longer than the shipped one: a
  * first handshake in a cold JVM, while the other suites run, can take longer than 2 s, and no test here waits it out.
  */
object AgentTestDesign:
  def of(obsUrl: String, gateway: GatewayDialer): Design =
    AgentDesign.of(config = config(obsUrl = obsUrl), gateway = gateway) +
      Design.newDesign
        .bindInstance[ObsConnector](
          UniObsConnector(url = obsUrl, password = Sensitive(ObsPassword), timeout = 5.seconds)
        )
        .bindInstance[ReconnectSchedule](ReconnectSchedule.Prompt)
