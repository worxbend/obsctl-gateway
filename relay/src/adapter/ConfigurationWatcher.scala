package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.relay.application.ConfigurationChanges
import com.worxbend.obsctl.relay.domain.{ConfigurationRevision, RelayConfig, RelayConfigSlot}
import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, InvalidPathException, Path}
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.util.control.NonFatal
import wvlet.uni.json.JSON.{JSONNull, JSONObject, JSONString, JSONValue}
import wvlet.uni.log.LogSupport
import wvlet.uni.text.parser.TextParseException
import wvlet.uni.text.yaml.YAML

/** The `relay.yml` a running relay watches, and the password file that document names. */
final case class WatchedConfigFile(path: Path)

/** Hashes `relay.yml` and its password file once a second. A changed pair is validated and then applied as a whole;
  * an invalid pair is logged and the running snapshot stays (SPEC 4.5). The hash taken at start is the file just
  * loaded, so the first tick does not rebuild it: a rebuild would replace the password salt.
  */
final class ConfigurationWatcher(
  file:    WatchedConfigFile,
  slot:    RelayConfigSlot,
  reader:  RelayConfigReader,
  changes: ConfigurationChanges,
) extends LogSupport:
  private val running  = AtomicBoolean(false)
  private val worker   = AtomicReference[Option[Thread]](None)
  private val applied  = AtomicReference[Option[ConfigurationWatcher.FileHash]](None)
  private val rejected = AtomicReference[Option[String]](None)

  def start(): Unit =
    rememberFiles()
    if running.compareAndSet(false, true) then
      val thread = Thread.ofVirtual().name("relay-config-watch").unstarted(() => watch())
      worker.set(Some(thread))
      thread.start()

  def stop(): Unit =
    running.set(false)
    worker.get().foreach { thread =>
      thread.interrupt()
      thread.join(ConfigurationWatcher.StopJoin): Unit
    }

  private def watch(): Unit =
    while running.get() do
      try
        Thread.sleep(ConfigurationWatcher.PollInterval)
        if running.get() then reloadIfChanged()
      catch
        case _: InterruptedException => ()
        case NonFatal(error)         => warn(s"the configuration was not reloaded: ${error.getMessage}")

  private def rememberFiles(): Unit =
    seen() match
      case Right(current) =>
        applied.set(Some(current.hash))
        rejected.set(None)
      case Left(problem) => reject(problem = problem)

  private def reloadIfChanged(): Unit =
    seen() match
      case Left(problem)  => reject(problem = problem)
      case Right(current) =>
        if applied.get().contains(current.hash) then ()
        else
          val password =
            if applied.get().forall(_.password != current.hash.password) then current.config.password
            else slot.current.password
          changes.apply(
            revision = ConfigurationRevision.between(
              previous = slot.current,
              proposed = current.config,
              password = password,
            )
          )
          applied.set(Some(current.hash))
          rejected.set(None)

  private def reject(problem: ConfigurationWatcher.Problem): Unit =
    if rejected.get().contains(problem.token) then ()
    else
      warn(s"rejected the configuration: ${problem.message}; the running configuration stays")
      rejected.set(Some(problem.token))

  private def seen(): Either[ConfigurationWatcher.Problem, ConfigurationWatcher.Seen] =
    readBytes(path = file.path).flatMap { configBytes =>
      val configHash = ConfigurationWatcher.digest(bytes = configBytes)
      passwordPath(bytes = configBytes).flatMap { path =>
        readBytes(path = path).flatMap { passwordBytes =>
          val passwordHash = ConfigurationWatcher.digest(bytes = passwordBytes)
          val token        = s"$configHash:$passwordHash"
          reader.read(file = file.path) match
            case Left(error)   => Left(ConfigurationWatcher.Problem(token = token, message = error.message))
            case Right(config) =>
              Right(
                ConfigurationWatcher.Seen(
                  hash   = ConfigurationWatcher.FileHash(configuration = configHash, password = passwordHash),
                  config = config,
                )
              )
        }
      }
    }

  private def readBytes(path: Path): Either[ConfigurationWatcher.Problem, Array[Byte]] =
    try Right(Files.readAllBytes(path))
    catch
      case error: IOException =>
        val message = s"cannot read ${path.getFileName}: ${error.getClass.getSimpleName}"
        Left(ConfigurationWatcher.Problem(token = message, message = message))

  private def passwordPath(bytes: Array[Byte]): Either[ConfigurationWatcher.Problem, Path] =
    document(bytes = bytes).flatMap { value =>
      value match
        case obj: JSONObject =>
          obj.get("password_file") match
            case Some(JSONString(text)) => resolve(text = text)
            case Some(_)                => Left(problem(message = "password_file is not text"))
            case None                   => Left(problem(message = "password_file is missing"))
        case _ => Left(problem(message = "relay.yml is not a mapping"))
    }

  private def document(bytes: Array[Byte]): Either[ConfigurationWatcher.Problem, JSONValue] =
    try Right(Option(YAML.parse(String(bytes, UTF_8))).getOrElse(JSONNull()))
    catch
      case error: TextParseException =>
        Left(problem(message = s"relay.yml could not be parsed: ${error.getMessage}"))
      case error: IllegalArgumentException =>
        Left(problem(message = s"relay.yml could not be parsed: ${error.getMessage}"))

  private def resolve(text: String): Either[ConfigurationWatcher.Problem, Path] =
    try
      val base = file.path.toAbsolutePath.normalize().getParent
      Right(base.resolve(text).normalize())
    catch case _: InvalidPathException => Left(problem(message = "password_file is not a file path"))

  private def problem(message: String): ConfigurationWatcher.Problem =
    ConfigurationWatcher.Problem(token = message, message = message)

object ConfigurationWatcher:
  private val PollInterval = Duration.ofSeconds(1)
  private val StopJoin     = Duration.ofSeconds(2)

  private def digest(bytes: Array[Byte]): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

  final private case class FileHash(configuration: String, password: String)
  final private case class Seen(hash: FileHash, config: RelayConfig)
  final private case class Problem(token: String, message: String)
