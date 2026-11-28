package com.worxbend.obsctl.spikes.t06

import java.nio.charset.StandardCharsets

/** Runs the external tools the spike drives (openssl, docker). A failing tool
  * is a broken setup, not a finding.
  */
object Commands:
  def run(command: Seq[String]): String =
    val process = ProcessBuilder(command*).redirectErrorStream(true).start()
    val output =
      String(process.getInputStream.readAllBytes(), StandardCharsets.UTF_8)
    val exitCode = process.waitFor()
    if exitCode != 0 then
      throw IllegalStateException(
        s"${command.mkString(" ")} exited with $exitCode:\n$output"
      )
    output
