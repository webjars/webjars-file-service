import App.given
import com.jamesward.zio_mavencentral.MavenCentral
import zio.*
import zio.http.*
import zio.json.*
import zio.json.ast.Json
import zio.stream.ZStream
import zio.test.*

/** What each kind of failure is answered with and logged as: heroku-ops alerts on `ERROR` lines. */
object FailureLoggingSpec extends ZIOSpecDefault:

  private given CanEqual[LogLevel, LogLevel] = CanEqual.derived

  private val gav     = MavenCentral.gav("org.webjars", "jquery", "3.2.1")
  private val fileKey = WebJarStore.fileKey(gav, s"${WebJarStore.webJarsPathPrefix}/jquery/3.2.1/jquery.js")

  private def s3Error(status: Int, code: String) =
    S3ObjectStore.S3Error("GetObject", BucketName("test"), fileKey, status, Some(code))

  /** Holds only the GAV's manifest; reads of its files and file list go to `read`. */
  private final case class FailingObjectStore(read: StoreKey => ZIO[Scope, Throwable, Option[StoredObject]]) extends ObjectStore:
    def get(key: StoreKey) =
      if key.value == WebJarStore.manifestKey(gav).value then
        val json = Chunk.fromArray("{}".getBytes)
        ZIO.some(StoredObject(Some(json.length.toLong), ZStream.fromChunk(json)))
      else read(key)
    def write(key: StoreKey, bytes: Array[Byte], contentType: Option[MediaType]) = ZIO.unit

  private def request(path: String)(read: StoreKey => ZIO[Scope, Throwable, Option[StoredObject]]) =
    App.app.runZIO(Request.get(URL.decode(path).toOption.get).addHeader("X-Request-ID", "req-1"))
      .provideSome[Scope](ZLayer.succeed[ObjectStore](FailingObjectStore(read)), WebJarStore.layer, Client.default, MavenCentral.MavenCentralRepo.live)

  private val problems: UIO[Chunk[ZTestLogger.LogEntry]] =
    ZTestLogger.logOutput.map(_.filter(_.logLevel >= LogLevel.Warning))

  private val filePath = "/files/org.webjars/jquery/3.2.1/jquery.js"

  private def failedRead(name: String, failure: Throwable, status: Status, level: LogLevel) =
    test(name):
      for
        file     <- request(filePath)(_ => ZIO.fail(failure))
        num      <- request("/numfiles/org.webjars/jquery/3.2.1")(_ => ZIO.fail(failure))
        logged   <- problems
      yield assertTrue(
        file.status == status,
        num.status == status,
        file.header(Header.CacheControl).contains(Header.CacheControl.NoStore),
        logged.map(_.logLevel) == Chunk(level, level),
        logged.forall(_.cause.failureOption.contains(failure)),
        logged.forall(_.annotations.get("request_id").contains("req-1")),
      )

  def spec = suite("failure logging")(
    failedRead("a refused S3 key is a 500 and an ERROR with its cause", s3Error(403, "AccessDenied"), Status.InternalServerError, LogLevel.Error),
    failedRead("S3 throttling is a 503 and only a WARN", s3Error(503, "SlowDown"), Status.ServiceUnavailable, LogLevel.Warning),
    failedRead("a lost S3 connection is a 503 and only a WARN", java.io.IOException("Connection reset"), Status.ServiceUnavailable, LogLevel.Warning),
    test("a stored webjar without its file list is a 500 and an ERROR, not a 404"):
      for
        response <- request("/numfiles/org.webjars/jquery/3.2.1")(_ => ZIO.none)
        logged   <- problems
      yield assertTrue(response.status == Status.InternalServerError, logged.map(_.logLevel) == Chunk(LogLevel.Error))
    ,
    test("a file the webjar doesn't have is a 404 and logs no problem"):
      for
        response <- request(filePath)(_ => ZIO.none)
        logged   <- problems
      yield assertTrue(response.status == Status.NotFound, logged.isEmpty)
    ,
    test("a route's defect is one ERROR with its cause and the request id"):
      val defect = IllegalStateException("bug")
      for
        response <- request(filePath)(_ => ZIO.die(defect))
        logged   <- problems
      yield assertTrue(
        response.status == Status.InternalServerError,
        logged.map(_.logLevel) == Chunk(LogLevel.Error),
        logged.forall(_.cause.dieOption.contains(defect)),
        logged.forall(_.annotations.get("request_id").contains("req-1")),
      )
    ,
    test("a body that fails after the status was sent is logged"):
      for
        response <- request(filePath)(_ => ZIO.some(StoredObject(None, ZStream.fail(s3Error(403, "AccessDenied")))))
        list     <- request("/listfiles/org.webjars/jquery/3.2.1")(_ => ZIO.fail(s3Error(503, "SlowDown")))
        _        <- response.body.asChunk.exit
        _        <- list.body.asChunk.exit
        logged   <- problems
      yield assertTrue(
        response.status == Status.Ok,
        logged.map(e => e.message() -> e.logLevel) == Chunk(
          s"webjar response body failed gav=$gav" -> LogLevel.Error,
          s"webjar response body failed gav=$gav" -> LogLevel.Warning,
        ),
      )
    ,
    test("a local disk failure or a defect isn't transient, Maven Central's are"):
      assertTrue(
        !FailureLog.isTransient(java.io.IOException("No space left on device")),
        !FailureLog.isTransient(java.nio.file.NoSuchFileException("/tmp/webjar-staging/x.jar")),
        !FailureLog.isTransient(IllegalStateException("bug")),
        FailureLog.isTransient(MavenCentral.TemporaryServerError(Response.status(Status.TooManyRequests))),
      )
    ,
    test("a mix of a transient failure and a defect is an ERROR, an interruption nothing"):
      for
        _      <- FailureLog.log("mixed", Cause.fail(s3Error(503, "SlowDown")) && Cause.die(IllegalStateException("bug")))
        _      <- FailureLog.log("interrupted", Cause.interrupt(FiberId.None))
        logged <- ZTestLogger.logOutput
      yield assertTrue(logged.map(e => e.message() -> e.logLevel) == Chunk("mixed" -> LogLevel.Error))
    ,
    test("a log line is one JSON object with level, message, cause and annotations"):
      val logger = AppLogging.format.toJsonLogger
      val line = logger(Trace.empty, FiberId.None, LogLevel.Error, () => "it \"broke\"\ntwice", Cause.die(IllegalStateException("bug")),
        FiberRefs.empty, Nil, Map("request_id" -> "req-1"))
      val fields = line.fromJson[Json.Obj].toOption.fold(Map.empty[String, Json])(_.toMap)
      assertTrue(
        !line.contains("\n"),
        fields.get("level").contains(Json.Str("ERROR")),
        fields.get("message").contains(Json.Str("it \"broke\"\ntwice")),
        fields.get("cause").exists(_.toString.contains("IllegalStateException: bug")),
        fields.get("request_id").contains(Json.Str("req-1")),
      )
    ,
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(1.minute)
