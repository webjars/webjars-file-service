import com.jamesward.zio_mavencentral.MavenCentral
import zio.*
import zio.logging.{ConsoleLoggerConfig, LogFilter, LogFormat, consoleJsonLogger}
import zio.logging.slf4j.bridge.Slf4jBridge

/** One JSON object per log line (a cause included), on stdout, which Heroku collects and heroku-ops reads. */
object AppLogging:

  /**
   * Like `LogFormat.default`, except that the cause is only there when there is one, and the annotations (the request
   * log's fields, `request_id`, `client_ip`) are fields of their own. `quoted` keeps an empty message from leaving
   * broken JSON.
   */
  val format: LogFormat =
    import LogFormat.*
    label("timestamp", timestamp) |-|
      label("level", level) |-|
      label("thread", fiberId) |-|
      label("message", quoted(line)) +
      (space + label("cause", cause)).filter(LogFilter.causeNonEmpty) +
      annotations

  val json: ZLayer[Any, Nothing, Unit] =
    Runtime.removeDefaultLoggers >>>
      consoleJsonLogger(ConsoleLoggerConfig(format, LogFilter.LogLevelByNameConfig(LogLevel.Info, Map.empty))) >>>
      Slf4jBridge.init(LogFilter.logLevelByName[Any](LogLevel.Info))

/**
 * Picks the level for a failed read, download or upload. heroku-ops alerts on `ERROR` lines, so those are failures
 * that need a fix here (a defect, a refused key, a broken object, a full disk); trouble elsewhere that passes by
 * itself (S3 or Maven Central throttling, failing or unreachable) is a `WARN`.
 */
object FailureLog:

  def isTransient(t: Throwable): Boolean =
    t match
      case e: S3ObjectStore.S3Error                                    => e.isTransient
      case _: MavenCentral.TemporaryServerError                        => true
      // Upstream's artifact is over a size limit: permanent, but nothing to fix here.
      case _: MavenCentral.LimitExceeded                               => true
      case _: java.util.zip.ZipException                               => false
      case _: java.nio.file.FileSystemException | _: java.io.FileNotFoundException => false
      // The rest of java.io is the network, except for a full disk, which has no type of its own.
      case e: java.io.IOException                                      => !Option(e.getMessage).exists(_.contains("No space left"))
      case _: io.netty.channel.ChannelException                        => true // read timeouts
      case _: io.netty.handler.codec.PrematureChannelClosureException  => true
      case _: java.util.concurrent.TimeoutException                    => true
      case _                                                           => false

  def log(message: String, cause: Cause[Throwable]): UIO[Unit] =
    if cause.isInterruptedOnly then ZIO.unit
    else if cause.defects.isEmpty && cause.failures.forall(isTransient) then ZIO.logWarningCause(message, cause)
    else ZIO.logErrorCause(message, cause)
