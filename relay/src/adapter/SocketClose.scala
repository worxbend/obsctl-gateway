package com.worxbend.obsctl.relay.adapter

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import wvlet.uni.http.WebSocketContext

private[adapter] object SocketClose:
  private val pending = ConcurrentHashMap.newKeySet[Thread]()

  /** `close` waits for a blocked `send` until the write timeout (F19), so it never runs on the caller's thread.
    * The worker starts before it is published: joining a virtual thread that is still new throws and aborts shutdown.
    */
  def inBackground(socket: WebSocketContext, code: Int, reason: String): Unit =
    val worker = Thread.ofVirtual().unstarted { () =>
      try socket.close(code, reason)
      finally pending.remove(Thread.currentThread()): Unit
    }
    worker.start()
    val _ = pending.add(worker)

  /** Listener stop joins these so the close frame is out before the server socket goes away. */
  def awaitPending(): Unit = pending.forEach { (worker: Thread) =>
    if worker.getState != Thread.State.NEW then worker.join(Duration.ofSeconds(2)): Unit
  }
