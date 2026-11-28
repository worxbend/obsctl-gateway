package com.worxbend.obsctl.agent.domain

/** The close codes the agent sends. Both of its WebSockets are clients on the JDK WebSocket client under Uni, which
  * sends only 1000, 1001, 1008 and 3000 to 4999 and drops any other close (T1.8). Forwarding every code is T2.1.
  */
object AgentCloseCode:
  val Normal: Int    = 1000
  val GoingAway: Int = 1001
  val Refused: Int   = 1008

  private val ApplicationCodes = 3000 to 4999

  /** `code` itself when the client can send it; otherwise 1001, so that the peer still learns the other side went away.
    */
  def sendable(code: Int): Int =
    if code == Normal || code == GoingAway || code == Refused || ApplicationCodes.contains(code) then code
    else GoingAway
