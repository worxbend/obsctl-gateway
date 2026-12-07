package com.worxbend.obsctl.e2e

import java.nio.file.Files
import java.nio.file.Path
import wvlet.uni.json.JSON.{JSONArray, JSONObject, JSONString, JSONValue}
import wvlet.uni.test.*
import wvlet.uni.text.yaml.YAML

/** `deploy/compose.yaml` as committed. No Docker. */
class ComposeFileTest extends UniTest:

  test("the relay service does not mount the certificate directory and the edge service does") {
    val file = StackFiles.find(relative = Path.of("deploy", "compose.yaml")).fold(problem => fail(problem), identity)
    val document = Option(YAML.parse(Files.readString(file))).getOrElse(fail("compose.yaml is empty"))
    val edge     = volumes(document = document, service = "edge")
    val relay    = volumes(document = document, service = "relay")
    edge.exists(_.contains("OBSCTL_CERTS_DIR")) shouldBe true
    edge.exists(_.contains("/certs")) shouldBe true
    relay.exists(_.contains("OBSCTL_CONFIG_DIR")) shouldBe true
    relay.exists(mount => mount.contains("OBSCTL_CERTS_DIR") || mount.contains("/certs")) shouldBe false
  }

  private def volumes(document: JSONValue, service: String): Seq[String] =
    field(value = field(value = document, name = "services"), name = service) match
      case body: JSONObject =>
        body.get("volumes") match
          case Some(JSONArray(items)) =>
            items.map {
              case JSONString(text) => text
              case _                => fail(s"$service volume is not text")
            }
          case _ => fail(s"$service has no volume list")
      case _ => fail(s"$service is not a mapping")

  private def field(value: JSONValue, name: String): JSONValue =
    value match
      case obj: JSONObject => obj.get(name).getOrElse(fail(s"missing $name"))
      case _               => fail(s"$name is not in a mapping")
