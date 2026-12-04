package com.worxbend.obsctl.agent

/** Drops Uni's process-wide WebSocket client so the next connection builds one from the current default `SSLContext`.
  * Production installs that context before any connection. Tests in this JVM may already have opened a plain `ws://`.
  */
object SharedWebSocketClient:
  def forget(): Unit =
    val holder = Class.forName("wvlet.uni.http.JavaWebSocketClient$")
    val module = holder.getField("MODULE$").get(null)
    val field  = holder.getDeclaredField("sharedHttpClient$lzy1")
    field.setAccessible(true)
    field.set(module, null)
