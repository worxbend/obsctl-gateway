package com.worxbend.obsctl.kernel

import java.io.IOException
import java.nio.file.{Files, InvalidPathException, NoSuchFileException, Path}
import wvlet.uni.json.JSON.{JSONArray, JSONBoolean, JSONLong, JSONNull, JSONObject, JSONString, JSONValue}
import wvlet.uni.surface.{OptionSurface, Parameter, Primitive, Surface}

/** Where a value sits in a document: `text` as `clients[0].name`, `name` as the last key (`name`). */
final private[kernel] case class ConfigKey(text: String, name: String):
  def child(childName: String): ConfigKey =
    ConfigKey(text = if text.isEmpty then childName else s"$text.$childName", name = childName)

  def element(index: Int): ConfigKey = ConfigKey(text = s"$text[$index]", name = name)

private[kernel] object ConfigKey:
  val Root: ConfigKey = ConfigKey(text = "", name = "")

/** Checks a parsed document against a configuration type, because `YAML.fromYaml` ignores unknown keys (F21) and
  * names neither the path of a missing key nor of a mistyped value. On the way it rewrites what the type asks to be
  * resolved: a `Path` against the configuration file's directory, and a `Sensitive[String]` under a `*_file` or
  * `*_env` key into the secret it refers to.
  */
final private[kernel] class ConfigResolver(baseDirectory: Path, environment: Map[String, String]):
  import ConfigResolver.FingerprintName

  /** Called from a generic method that is not inline, `Surface.of` sees `Object` with no fields; checking against that
    * would pass every file unchecked, so a root type that is not a case class is a defect.
    */
  def resolveDocument(document: JSONValue, surface: Surface): Either[ConfigError, JSONValue] =
    if !isRecord(surface.dealias) then
      throw IllegalArgumentException(
        s"${surface.fullName} is not a case class, so there are no keys to check the file against; " +
          "call ConfigFile.load where the configuration type is known"
      )
    resolve(value = document, surface = surface, key = ConfigKey.Root)

  private def resolve(value: JSONValue, surface: Surface, key: ConfigKey): Either[ConfigError, JSONValue] =
    surface.dealias match
      // An opaque type dealiases to its representation, so the fingerprint is recognised by its own name.
      case _ if surface.fullName == FingerprintName =>
        text(value = value, key = key).flatMap(written => resolveFingerprint(text = written, key = key))
      case option: OptionSurface =>
        resolveOptional(value = value, element = option.elementSurface, key = key)
      case other if other.rawType == classOf[Path] =>
        text(value = value, key = key).flatMap(written => resolvePath(text = written, key = key)).map(asJson)
      case other if other.rawType == classOf[Sensitive[?]] =>
        text(value = value, key = key).flatMap(reference => resolveSecret(reference = reference, key = key))
      case other if other.isSeq     => resolveList(value = value, element = elementOf(other), key = key)
      case other if isRecord(other) => resolveRecord(value = value, surface = other, key = key)
      case other                    => checkScalar(value = value, surface = other, key = key)

  private def resolveOptional(value: JSONValue, element: Surface, key: ConfigKey): Either[ConfigError, JSONValue] =
    value match
      case JSONNull() => Right(value)
      case _          => resolve(value = value, surface = element, key = key)

  private def resolveList(value: JSONValue, element: Surface, key: ConfigKey): Either[ConfigError, JSONValue] =
    value match
      case JSONArray(elements) =>
        resolveEach(items = elements.zipWithIndex) { (item, index) =>
          resolve(value = item, surface = element, key = key.element(index))
        }
          .map(JSONArray(_))
      case _ => Left(ConfigError.WrongType(key = key.text, expected = "a list"))

  private def resolveRecord(value: JSONValue, surface: Surface, key: ConfigKey): Either[ConfigError, JSONValue] =
    value match
      case record @ JSONObject(entries) =>
        val fieldNames = surface.params.map(_.name).toSet
        entries.collectFirst { case (name, _) if !fieldNames.contains(name) => name } match
          case Some(unknown) => Left(ConfigError.UnknownKey(key = key.child(unknown).text))
          case None          =>
            resolveEach(items = surface.params)(field => resolveField(record = record, field = field, key = key))
              .map(fields => JSONObject(fields.flatten))
      case _ => Left(ConfigError.WrongType(key = key.text, expected = "a mapping"))

  private def resolveField(
    record: JSONObject,
    field:  Parameter,
    key:    ConfigKey,
  ): Either[ConfigError, Option[(String, JSONValue)]] =
    val fieldKey = key.child(field.name)
    record.get(field.name) match
      case Some(value) =>
        resolve(value = value, surface = field.surface, key = fieldKey).map(resolved => Some(field.name -> resolved))
      case None if mayBeAbsent(field) => Right(None)
      case None                       => Left(ConfigError.MissingKey(key = fieldKey.text))

  // The decoder fills an absent field with `None` or its default value.
  private def mayBeAbsent(field: Parameter): Boolean = field.surface.isOption || field.getDefaultValue.isDefined

  private def checkScalar(value: JSONValue, surface: Surface, key: ConfigKey): Either[ConfigError, JSONValue] =
    ScalarKind.of(surface) match
      case Some(kind) if !kind.accepts(value) =>
        Left(ConfigError.WrongType(key = key.text, expected = kind.description))
      case _ => Right(value)

  private def text(value: JSONValue, key: ConfigKey): Either[ConfigError, String] =
    value match
      case JSONString(text) => Right(text)
      case _                => Left(ConfigError.WrongType(key = key.text, expected = "a string"))

  private def resolvePath(text: String, key: ConfigKey): Either[ConfigError, Path] =
    try Right(baseDirectory.resolve(text).normalize())
    catch case _: InvalidPathException => Left(ConfigError.WrongType(key = key.text, expected = "a file path"))

  private def resolveFingerprint(text: String, key: ConfigKey): Either[ConfigError, JSONValue] =
    CertificateFingerprint
      .parse(text = text)
      .left
      .map(error => ConfigError.InvalidFingerprint(key = key.text, error = error))
      .map(fingerprint => JSONString(fingerprint.canonical))

  private def resolveSecret(reference: String, key: ConfigKey): Either[ConfigError, JSONValue] =
    val secret =
      if key.name.endsWith("_file") then
        resolvePath(text = reference, key = key).flatMap(file => readSecretFile(file = file, key = key))
      else if key.name.endsWith("_env") then
        environment
          .get(reference)
          .toRight(secretUnavailable(key = key, error = SecretError.EnvironmentVariableMissing(name = reference)))
      else
        throw IllegalArgumentException(s"'${key.text}' holds a Sensitive value, so its name must end in _file or _env")
    secret.map(JSONString(_))

  private def readSecretFile(file: Path, key: ConfigKey): Either[ConfigError, String] =
    OwnerOnlyFile.secret(file = file)(posixPermissions = path => Files.getPosixFilePermissions(path)) match
      case Left(error) => Left(secretUnavailable(key = key, error = error))
      case Right(())   => readSecretText(file = file, key = key)

  private def readSecretText(file: Path, key: ConfigKey): Either[ConfigError, String] =
    try Right(withoutTrailingNewline(Files.readString(file)))
    catch
      case _: NoSuchFileException =>
        Left(secretUnavailable(key = key, error = SecretError.FileMissing(file = file)))
      case e: IOException =>
        Left(secretUnavailable(key = key, error = SecretError.FileUnreadable(file = file, reason = e.toString)))

  private def secretUnavailable(key: ConfigKey, error: SecretError): ConfigError =
    ConfigError.SecretUnavailable(key = key.text, error = error)

  private def asJson(path: Path): JSONValue = JSONString(path.toString)

  private def elementOf(seq: Surface): Surface = seq.typeArgs match
    case Seq(element) => element
    case other        => throw IllegalArgumentException(s"${seq.name} has type arguments $other, not one element type")

  private def isRecord(surface: Surface): Boolean =
    surface.params.nonEmpty && !surface.isPrimitive && !surface.isMap && !surface.isArray

  private def resolveEach[A, B](items: Seq[A])(step: A => Either[ConfigError, B]): Either[ConfigError, Vector[B]] =
    items.foldLeft[Either[ConfigError, Vector[B]]](Right(Vector.empty)) { (done, item) =>
      done.flatMap(resolved => step(item).map(resolved :+ _))
    }

  // A file edited on Windows ends in CRLF; either way only the one line break an editor adds is removed.
  private def withoutTrailingNewline(content: String): String =
    if content.endsWith("\r\n") then content.dropRight(2) else content.stripSuffix("\n")

private[kernel] object ConfigResolver:
  private val FingerprintName: String = Surface.of[CertificateFingerprint].fullName

/** Scalars the resolver checks itself, because the decoder coerces numbers to text and reports no path. */
private enum ScalarKind(val description: String):
  case Text        extends ScalarKind("a string")
  case Integer     extends ScalarKind("an integer")
  case LongInteger extends ScalarKind("an integer")
  case Flag        extends ScalarKind("true or false")

  def accepts(value: JSONValue): Boolean = (this, value) match
    case (Text, JSONString(_))       => true
    case (Integer, JSONLong(number)) => number.isValidInt
    case (LongInteger, JSONLong(_))  => true
    case (Flag, JSONBoolean(_))      => true
    case _                           => false

private object ScalarKind:
  def of(surface: Surface): Option[ScalarKind] = surface match
    case Primitive.String  => Some(Text)
    case Primitive.Int     => Some(Integer)
    case Primitive.Long    => Some(LongInteger)
    case Primitive.Boolean => Some(Flag)
    case _                 => None
