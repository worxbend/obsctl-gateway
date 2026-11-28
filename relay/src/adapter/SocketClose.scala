package com.worxbend.obsctl.relay.adapter

import wvlet.uni.http.WebSocketContext

private[adapter] object SocketClose:
  /** `close` waits for a blocked `send` until the write timeout (F19), so it never runs on the caller's thread. */
  def inBackground(socket: WebSocketContext, code: Int, reason: String): Unit =
    val _ = Thread.ofVirtual().start(() => socket.close(code, reason))
