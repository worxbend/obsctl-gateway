package com.worxbend.obsctl.kernel

import java.io.IOException
import java.nio.file.{Files, Path}
import wvlet.uni.json.JSON.{JSONNull, JSONValue}
import wvlet.uni.msgpack.spi.{Packer, Unpacker}
import wvlet.uni.surface.Surface
import wvlet.uni.text.parser.TextParseException
import wvlet.uni.text.yaml.YAML
import wvlet.uni.weaver.{Weaver, WeaverConfig, WeaverContext}

/** Loads a YAML configuration file into a case class whose field names are the file's keys.
  *
  * Every key of the file must be a field, and every field that is neither an `Option` nor has a default value must be
  * in the file; an absent field with a default takes it. A `Path` field resolves against the file's directory. A
  * `Sensitive[String]` field named `*_file` holds the content of the file it names, without one trailing newline; one
  * named `*_env` holds the value of the environment variable it names. Declaring a `Path` field needs
  * `import ConfigFile.given`.
  */
object ConfigFile:

  given Weaver[Path] = new Weaver[Path]:
    def pack(packer: Packer, path: Path, config: WeaverConfig): Unit =
      Weaver.stringWeaver.pack(p = packer, v = path.toString, config = config)

    def unpack(unpacker: Unpacker, context: WeaverContext): Unit =
      Weaver.stringWeaver.unpack(u = unpacker, context = context)
      if !context.hasError then context.setObject(v = Path.of(context.getString))

  inline def load[A](file: Path, environment: Map[String, String])(using weaver: Weaver[A]): Either[ConfigError, A] =
    decode(file = file, environment = environment, surface = Surface.of[A], weaver = weaver)

  private def decode[A](
    file:        Path,
    environment: Map[String, String],
    surface:     Surface,
    weaver:      Weaver[A],
  ): Either[ConfigError, A] =
    val resolver = ConfigResolver(baseDirectory = file.toAbsolutePath.normalize().getParent, environment = environment)
    for
      text     <- read(file)
      document <- parse(file = file, text = text)
      resolved <- resolver.resolveDocument(document = document, surface = surface)
      config   <- construct(document = resolved, weaver = weaver)
    yield config

  private def read(file: Path): Either[ConfigError, String] =
    try Right(Files.readString(file))
    catch case e: IOException => Left(ConfigError.Unreadable(file = file, reason = e.toString))

  // `YAML.parse` returns null for a document without content, and throws IllegalArgumentException for a file with
  // several documents (`---`).
  private def parse(file: Path, text: String): Either[ConfigError, JSONValue] =
    try Right(Option(YAML.parse(text)).getOrElse(JSONNull()))
    catch
      case e: TextParseException       => Left(ConfigError.MalformedYaml(file = file, reason = e.getMessage))
      case e: IllegalArgumentException => Left(ConfigError.MalformedYaml(file = file, reason = e.getMessage))

  // The resolver has checked keys and scalar types; what the decoder can still refuse is a type the resolver does not
  // know, such as an enum.
  private def construct[A](document: JSONValue, weaver: Weaver[A]): Either[ConfigError, A] =
    try Right(weaver.fromJSONValue(document))
    catch case e: IllegalArgumentException => Left(ConfigError.InvalidValue(reason = e.getMessage))
