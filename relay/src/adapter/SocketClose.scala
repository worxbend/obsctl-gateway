package com.worxbend.obsctl.relay.adapter

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import wvlet.uni.http.WebSocketContext

private[adapter] object SocketClose:
  private val pending = ConcurrentHashMap.newKeySet[Thread]()

  /** `close` waits for a blocked `send` until the write timeout (F19), so it never runs on the caller's thread. */
  def inBackground(socket: WebSocketContext, code: Int, reason: String): Unit =
    val worker = Thread.ofVirtual().unstarted { () =>
      try socket.close(code, reason)
      finally
        val _ = pending.remove(Thread.currentThread())
    }
    val _ = pending.add(worker)
    worker.start()

  /** Listener stop joins these so the close frame is out before the server socket goes away. */
  def awaitPending(): Unit = pending.forEach { (worker: Thread) =>
    worker.join(Duration.ofSeconds(2)): Unit
  }
