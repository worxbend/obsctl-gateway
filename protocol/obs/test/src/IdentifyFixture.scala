package com.worxbend.obsctl.protocol.obs

import java.nio.charset.StandardCharsets.UTF_8
import scala.util.Using

/** One client's Identify from SPEC 10, kept in `identify/<client>.json` on the test classpath. The file holds the
  * frame the client sends when challenged, with `{{authentication}}` where a test puts the response to its live
  * challenge. Other modules' tests reach these through a `moduleDeps` entry on `protocol.obs.test`.
  */
final case class IdentifyFixture(
  client:             String,
  eventSubscriptions: Long,
  subprotocol:        Option[String],
  isParserOnly:       Boolean,
):
  def template: String =
    val resource = s"/identify/$client.json"
    val stream   = Option(getClass.getResourceAsStream(resource))
      .getOrElse(throw IllegalStateException(s"test resource $resource is missing"))
    Using.resource(stream)(input => String(input.readAllBytes(), UTF_8))

  def frame(authentication: String): String = template.replace(IdentifyFixture.Placeholder, authentication)

object IdentifyFixture:
  val Placeholder: String = "{{authentication}}"

  /** SPEC 10's table. macropad-obs cannot dial a public gateway, so its fixture only exercises the parser. */
  val all: List[IdentifyFixture] = List(
    IdentifyFixture(client = "obsctl", eventSubscriptions    = 65615L, subprotocol = None, isParserOnly = false),
    IdentifyFixture(client = "obsctl-rs", eventSubscriptions = 65615L, subprotocol = None, isParserOnly = false),
    IdentifyFixture(client = "obs-stats", eventSubscriptions = 67583L, subprotocol = None, isParserOnly = false),
    IdentifyFixture(client = "scenedeck", eventSubscriptions = 69631L, subprotocol = None, isParserOnly = false),
    IdentifyFixture(
      client             = "scenedeck-android",
      eventSubscriptions = 67583L,
      subprotocol        = Some("obswebsocket.json"),
      isParserOnly       = false,
    ),
    IdentifyFixture(client = "macropad-obs", eventSubscriptions = 1118L, subprotocol = None, isParserOnly = true),
  )
