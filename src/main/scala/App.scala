import com.jamesward.zio_mavencentral.{GavCacheMiddleware, MavenCentral}
import zio.*
import zio.http.*
import zio.http.codec.PathCodec
import zio.stream.ZStream

import java.io.FileNotFoundException
import java.lang.management.{BufferPoolMXBean, ManagementFactory, MemoryPoolMXBean}
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import scala.jdk.CollectionConverters.*

object App extends ZIOAppDefault:

  override val bootstrap: ZLayer[ZIOAppArgs, Any, Any] = AppLogging.json

  given CanEqual[Path, Path] = CanEqual.derived
  given CanEqual[Method, Method] = CanEqual.derived
  given CanEqual[Status, Status] = CanEqual.derived

  val webJarsPathPrefix: String = WebJarStore.webJarsPathPrefix

  type FilesEnv = Client & MavenCentral.MavenCentralRepo & WebJarStore

  // todo: use CORS Middleware from ZIO HTTP: https://ziohttp.com/reference/aop/middleware#access-control-allow-origin-cors-middleware
  // CORS middleware that adds Access-Control-Allow-Origin: * to all responses
  val corsMiddleware: HandlerAspect[Any, Unit] =
    HandlerAspect.interceptOutgoingHandler(Handler.fromFunction[Response] { response =>
      response.addHeader(Header.AccessControlAllowOrigin.All)
    })

  /**
   * Bracket pair around `GavCacheMiddleware` that adapts it to our
   * `/files/<groupId>/<artifactId>/<version>/<rest>` URL shape.
   *
   * `GavCacheMiddleware` parses GAV from the first three path segments,
   * so applying it directly to our routes wouldn't match. Instead of
   * reimplementing the middleware, we briefly rewrite the request path
   * to drop the `files` segment for the duration of the cache check,
   * then restore it before the request reaches the route table.
   *
   * The bracket is applied **only to the `/files/...` route subset**
   * (see `filesRoutes`/`otherRoutes` in `run`). Applying it around the
   * full route table would mis-prefix non-`/files` paths like
   * `/listfiles/...`, `/numfiles/...`, and `/robots.txt`, producing a
   * 308 redirect storm where each iteration grows the path.
   *
   * Composition (outermost → innermost):
   *
   *   stripFilesPrefix          // path: /files/g/a/v/rest → /g/a/v/rest
   *   GavCacheMiddleware.notModified  // 304 short-circuit on /g/a/v/rest
   *   GavCacheMiddleware.cacheHeaders // stable ETag + LM on /g/a/v/rest
   *   restoreFilesPrefix        // path: /g/a/v/rest → /files/g/a/v/rest
   *   filesRoutes
   *
   * The 304 path's `ETag` is derived from the stripped path (`/g/a/v/rest`).
   * Stability across dyno cycles is what matters for CDN revalidation;
   * the absolute ETag value just needs to be self-consistent. Clients
   * round-trip whatever value we sent, and `notModified` short-circuits
   * any conditional GET to an immutable GAV path regardless of validator
   * value, so this is sound.
   */
  private val FilesPrefix: Path = Path.root / "files"

  val stripFilesPrefix: HandlerAspect[Any, Unit] =
    HandlerAspect.interceptIncomingHandler:
      Handler.fromFunctionZIO[Request]: request =>
        // `unnest` drops the prefix Path's full size — i.e. both the leading
        // slash and the `files` segment. A naive `drop(1)` would drop only
        // the leading slash (zio-http treats slashes as positional segments
        // for `drop`), leaving `files` in place; combined with the restore
        // below, that produced `/files/files/...` paths and the redirect
        // loop we saw in production.
        ZIO.succeed((request.updatePath(_.unnest(FilesPrefix)), ()))

  val restoreFilesPrefix: HandlerAspect[Any, Unit] =
    HandlerAspect.interceptIncomingHandler:
      Handler.fromFunctionZIO[Request]: request =>
        ZIO.succeed((request.updatePath(p => FilesPrefix ++ p), ()))

  /**
   * Counter of HTTP responses currently streaming a webjar file (from the
   * object store or a staged local jar). Incremented when the response body
   * starts and decremented when its scope closes (success, error, or
   * interrupt). If it climbs without bound, requests are leaking streams.
   */
  private val inFlightStreams: AtomicLong = AtomicLong(0L)


  /**
   * JVM management beans, captured once at class init. `oldGenPool` and
   * `directBufferPool` are looked up by name because the canonical pool
   * names depend on the GC algorithm (G1 → "G1 Old Gen", Parallel → "PS
   * Old Gen", Serial → "Tenured Gen") and on JDK version.
   *
   * `unixOsBean` is `Some` on Linux/macOS (Heroku is Linux). Open file
   * descriptor count is the cheapest proxy for "how many `ZipFile`
   * instances does the cache currently hold open"; one fd per cached jar
   * is the model we want to validate.
   */
  private val memoryBean = ManagementFactory.getMemoryMXBean.nn
  private val threadBean = ManagementFactory.getThreadMXBean.nn

  private val oldGenPool: Option[MemoryPoolMXBean] =
    ManagementFactory.getMemoryPoolMXBeans.nn.asScala.toList
      .find: p =>
        val name = p.getName.nn
        name.contains("Old") || name.contains("Tenured")

  private val directBufferPool: Option[BufferPoolMXBean] =
    ManagementFactory.getPlatformMXBeans(classOf[BufferPoolMXBean]).nn.asScala.toList
      .find(_.getName.nn == "direct")

  private val unixOsBean: Option[com.sun.management.UnixOperatingSystemMXBean] =
    ManagementFactory.getOperatingSystemMXBean match
      case b: com.sun.management.UnixOperatingSystemMXBean => Some(b)
      case _                                               => None

  /**
   * Background fiber: emit a structured snapshot every 30s of heap/old-gen/
   * direct/fd counts alongside the staging jar cache, the object-store
   * population state (including busy rejections), and the in-flight stream count.
   * Every value is on one line so `grep memory_snapshot` plots cleanly.
   */
  val snapshotLogger: ZIO[WebJarStore, Nothing, Long] =
    ZIO.serviceWithZIO[WebJarStore]: store =>
      store.stagedCount.zip(store.stagedBytes).zip(store.storedCount).zip(store.uploadingCount).zip(store.busyCount).zip(store.absentCount).zip(store.uploadsLastHour).zip(store.rateLimitedCount).zip(store.fileLists.loadedCount).zip(store.fileLists.loadedBytes).flatMap: (staged, stagedBytes, storedGavs, uploadingGavs, busy, absentGavs, uploadsLastHour, rateLimited, fileLists, fileListBytes) =>
        ZIO.succeed:
          val heap          = memoryBean.getHeapMemoryUsage.nn
          val (oldUsed, oldMax) = oldGenPool match
            case Some(p) =>
              val u = p.getUsage.nn
              (u.getUsed, u.getMax)
            case None => (-1L, -1L)
          val directUsed = directBufferPool.fold(0L)(_.getMemoryUsed)
          val openFds    = unixOsBean.fold(-1L)(_.getOpenFileDescriptorCount)
          val inFlight   = inFlightStreams.get()
          (heap.getUsed, heap.getMax, oldUsed, oldMax, directUsed, openFds, inFlight, threadBean.getThreadCount, threadBean.getPeakThreadCount, fileLists, fileListBytes)
        .flatMap: (heapUsed, heapMax, oldUsed, oldMax, directUsed, openFds, inFlight, threads, peakThreads, fileLists, fileListBytes) =>
          ZIO.logInfo(
            s"memory_snapshot " +
              s"heap_used_mb=${heapUsed / 1024 / 1024} " +
              s"heap_max_mb=${heapMax / 1024 / 1024} " +
              s"old_used_mb=${oldUsed / 1024 / 1024} " +
              s"old_max_mb=${oldMax / 1024 / 1024} " +
              s"direct_used_mb=${directUsed / 1024 / 1024} " +
              s"open_fds=$openFds " +
              s"threads=$threads " +
              s"peak_threads=$peakThreads " +
              s"staged_jars=$staged " +
              s"staged_mb=${stagedBytes / 1024 / 1024} " +
              s"stored_gavs=$storedGavs " +
              s"uploading_gavs=$uploadingGavs " +
              s"absent_gavs=$absentGavs " +
              s"uploads_busy_total=$busy " +
              s"uploads_last_hour=$uploadsLastHour " +
              s"uploads_rate_limited_total=$rateLimited " +
              s"file_lists=$fileLists " +
              s"file_lists_mb=${fileListBytes / 1024 / 1024} " +
              s"in_flight_streams=$inFlight"
          )
    .repeat(Schedule.fixed(30.seconds))

  case class JarDetails(etag: Option[Header.ETag], lastModified: Option[Header.LastModified], contents: ZStream[Any, Throwable, String])

  /**
   * Map the download path's typed errors into the Throwable channel the
   * route handlers use: `NotFoundError` → `FileNotFoundException` (404),
   * `UpstreamCorruptError` (Maven Central served bytes that aren't a valid
   * jar, e.g. `webvr-polyfill-dpdb/1.0.7.jar` is 16 KB of null bytes) →
   * [[WebJarCorruptException]] (422), [[UploadsBusy]] / [[UpstreamUnavailable]]
   * → [[TemporarilyUnavailableException]] (503).
   */
  private def fetch(gav: MavenCentral.GroupArtifactVersion): ZIO[FilesEnv, java.io.IOException, WebJarSource] =
    ZIO.serviceWithZIO[WebJarStore](_.fetch(gav)).mapError:
      case _: MavenCentral.NotFoundError =>
        FileNotFoundException(s"WebJar not found: $gav")
      case e: UpstreamCorrupt =>
        WebJarCorruptException(s"WebJar bytes are corrupt: ${e.gav} (size=${e.sizeBytes}B): ${e.reason}")
      case _: UploadsBusy =>
        TemporarilyUnavailableException(s"WebJar $gav is not stored yet and all upload slots are busy")
      case _: UploadsRateLimited =>
        TemporarilyUnavailableException(s"WebJar $gav is not stored yet and the hourly upload limit is reached")
      case e: UpstreamUnavailable =>
        TemporarilyUnavailableException(s"WebJar $gav could not be fetched from Maven Central: ${e.reason}")

  /** The source for a GAV, downloading it from Maven Central if it isn't stored or staged. */
  def webJarSource(gav: MavenCentral.GroupArtifactVersion): ZIO[FilesEnv, java.io.IOException, WebJarSource] =
    ZIO.serviceWithZIO[WebJarStore](_.known(gav)).someOrElseZIO(fetch(gav))

  final class WebJarCorruptException(message: String) extends java.io.IOException(message)
  /** The webjar exists but has no such file; immutable, so the 404 is cacheable. */
  final class FileNotInWebJarException(message: String) extends FileNotFoundException(message)
  final class TemporarilyUnavailableException(message: String) extends java.io.IOException(message)

  /** How long clients should wait before retrying a 503. */
  private val busyRetryAfter: Duration = 30.seconds

  /**
   * CDN lifetime of a 404 for a file a webjar doesn't have. GAVs are
   * immutable so it could be longer; a day bounds the damage of a wrong 404.
   */
  private val missingFileMaxAge: Duration = 1.day

  /**
   * Map an error from a `/files`/`/listfiles`/`/numfiles` request flow
   * to an HTTP response. [[WebJarCorruptException]] becomes 422 (the
   * artifact exists but cannot be processed); [[TemporarilyUnavailableException]]
   * becomes an uncacheable 503 with `Retry-After`; [[FileNotInWebJarException]]
   * becomes a CDN-cacheable 404; a webjar or file that isn't there is an
   * uncached 404 (it may be published later). Anything else is our failure, so
   * it is logged (see [[FailureLog]]) and is a 503 if it passes by itself, else
   * an uncacheable 500: never a 404, which callers take as "doesn't exist".
   */
  private def errorResponse(gav: MavenCentral.GroupArtifactVersion)(t: Throwable): UIO[Response] =
    t match
      case _: WebJarCorruptException | _: FileNotInWebJarException | _: TemporarilyUnavailableException | _: FileNotFoundException | _: java.nio.file.NoSuchFileException =>
        ZIO.succeed(expectedErrorResponse(t))
      case _ =>
        FailureLog.log(s"webjar request failed gav=$gav", Cause.fail(t)).as:
          if FailureLog.isTransient(t) then
            expectedErrorResponse(TemporarilyUnavailableException(s"WebJar $gav could not be read from storage"))
          else
            Response(Status.InternalServerError, Headers(Header.CacheControl.NoStore), Body.fromString(s"WebJar $gav could not be read"))

  private def expectedErrorResponse(t: Throwable): Response =
    t match
      case _: WebJarCorruptException =>
        Response(
          Status.UnprocessableEntity,
          body = Body.fromString(t.getMessage),
        )
      case _: FileNotInWebJarException =>
        Response(
          Status.NotFound,
          Headers(Header.CacheControl.Multiple(NonEmptyChunk(Header.CacheControl.Public, Header.CacheControl.MaxAge(missingFileMaxAge.toSeconds.toInt)))),
          Body.fromString(t.getMessage),
        )
      case _: TemporarilyUnavailableException =>
        Response(
          Status.ServiceUnavailable,
          Headers(Header.Custom("Retry-After", busyRetryAfter.toSeconds.toString), Header.CacheControl.NoStore),
          Body.fromString(t.getMessage),
        )
      case _ =>
        Response.notFound(t.getMessage)

  def fetchFileList(gav: MavenCentral.GroupArtifactVersion): ZIO[FilesEnv, Throwable, JarDetails] =
    webJarSource(gav).map: source =>
      JarDetails(
        source.meta.maybeEtag,
        source.meta.maybeLastModified.map(Header.LastModified(_)),
        source.fileNames,
      )

  /** Stream the bytes of a single jar entry; fails with `NoSuchFileException` if it's missing. */
  def readFileFromJar(gav: MavenCentral.GroupArtifactVersion, entryPath: String): ZStream[FilesEnv, Throwable, Byte] =
    ZStream.unwrapScoped:
      webJarSource(gav).flatMap(_.open(entryPath)).someOrFail(java.nio.file.NoSuchFileException(entryPath))

  /**
   * Respond with a webjar file. Conditional requests are answered without
   * touching storage; otherwise the first existing candidate entry (see
   * [[WebJarSource.candidates]]) is streamed. The body stream lives in the
   * request's scope, which the server closes once the response is sent.
   */
  def serveFile(source: WebJarSource, file: Path, request: Request): ZIO[Scope, Throwable, Response] =
    val etag         = source.meta.maybeEtag
    val lastModified = source.meta.maybeLastModified.map(Header.LastModified(_))

    val etagMatches = (request.header(Header.IfNoneMatch), etag) match
      case (Some(ifNoneMatch), Some(serverEtag)) =>
        ifNoneMatch.renderedValue.contains(serverEtag.renderedValue) ||
          ifNoneMatch.renderedValue.contains("*")
      case _ => false

    val notModified = (request.header(Header.IfModifiedSince), lastModified) match
      case (Some(ifModifiedSince), Some(serverLastModified)) =>
        !serverLastModified.value.isAfter(ifModifiedSince.value)
      case _ => false

    def headers(entry: String) =
      Headers(Header.CacheControl.Multiple(NonEmptyChunk(Header.CacheControl.Public, Header.CacheControl.MaxAge(31536000), Header.CacheControl.Immutable)))
        .addHeaders(Headers(entry.split('.').lastOption.flatMap(MediaType.forFileExtension).map(Header.ContentType(_)).toSeq))
        .addHeaders(Headers(etag.toSeq))
        .addHeaders(Headers(lastModified.toSeq))

    if etagMatches || notModified then
      ZIO.succeed(Response(status = Status.NotModified, headers = headers(file.encode)))
    else
      firstExisting(source, source.candidates(file.encode)).map: (entry, body) =>
        // `unwrapScoped` + `acquireRelease` keeps the `inFlightStreams` gauge
        // accurate across success, stream error, and client interrupt (H27).
        val counted: ZStream[Any, Throwable, Byte] =
          ZStream.unwrapScoped[Any]:
            ZIO.acquireRelease(ZIO.succeed(inFlightStreams.incrementAndGet()))(_ => ZIO.succeed(inFlightStreams.decrementAndGet()))
              .as(body)
        Response(status = Status.Ok, headers = headers(entry), body = Body.fromStreamChunked(logBodyFailure(source.webJar, counted)))

  /** The status is already sent when a body fails, and zio-http closes the connection without logging why. */
  private def logBodyFailure[A](gav: MavenCentral.GroupArtifactVersion, body: ZStream[Any, Throwable, A]): ZStream[Any, Throwable, A] =
    body.tapErrorCause(FailureLog.log(s"webjar response body failed gav=$gav", _))

  private def firstExisting(source: WebJarSource, entries: List[String]): ZIO[Scope, Throwable, (String, ZStream[Any, Throwable, Byte])] =
    entries match
      case Nil => ZIO.fail(FileNotInWebJarException("file not found in WebJar"))
      case entry :: rest =>
        source.open(entry).flatMap:
          case Some(body) => ZIO.succeed(entry -> body)
          case None       => firstExisting(source, rest)

  def fileHandler(gav: MavenCentral.GroupArtifactVersion, file: Path, request: Request): Handler[FilesEnv, Nothing, (MavenCentral.GroupArtifactVersion, Path, Request), Response] =
    Handler.scoped[FilesEnv]:
      Handler.fromZIO:
        if gav.groupId.toString.startsWith("org.webjars") then
          ZIO.serviceWithZIO[WebJarStore](_.known(gav)).flatMap: maybeSource =>
            val sourceLabel = maybeSource.fold("MISS"):
              case _: WebJarSource.Stored => "STORED"
              case _: WebJarSource.Local  => "LOCAL"
            ZIO.logInfo(s"webjar_source=$sourceLabel gav=$gav") *>
              maybeSource.fold(fetch(gav))(ZIO.succeed(_))
                .flatMap(serveFile(_, file, request))
                .catchAll(errorResponse(gav))
        else
          val path = Path.root / "files" / "org.webjars" ++ request.url.path.drop(2)
          ZIO.succeed(Response.redirect(request.url.path(path), true))

  def listFilesHandler(gav: MavenCentral.GroupArtifactVersion, req: Request): Handler[FilesEnv, Nothing, (MavenCentral.GroupArtifactVersion, Request), Response] =
    Handler.fromZIO:
      fetchFileList(gav)
    .flatMap:
      jarDetails =>
        val jsonStream: ZStream[Any, Throwable, String] =
          ZStream.succeed("[") ++
            jarDetails.contents.map("\"" + _ + "\"").intersperse(",") ++
            ZStream.succeed("]")

        // todo cache headers
        Handler.fromStreamChunked(logBodyFailure(gav, jsonStream))
          .map(_.contentType(MediaType.application.json))
    .catchAll:
      e => Handler.fromZIO(errorResponse(gav)(e))

  def numFilesHandler(gav: MavenCentral.GroupArtifactVersion, req: Request): Handler[FilesEnv, Nothing, (MavenCentral.GroupArtifactVersion, Request), Response] =
    // todo cache headers
    Handler.fromZIO:
      fetchFileList(gav)
        .flatMap(_.contents.runCount)
        .map(num => Response.text(num.toString))
    .catchAll:
      e => Handler.fromZIO(errorResponse(gav)(e))

  val fileOptionsHandler: Handler[Any, Nothing, Request, Response] =
    Handler.fromFunction[Request] { _ =>
      Response.ok.addHeader(Header.AccessControlAllowHeaders.All)
    }

  val corsPreflightHandler: Handler[Any, Nothing, Request, Response] =
    Handler.fromFunction[Request] { _ =>
      Response.ok
        .addHeader(Header.AccessControlAllowOrigin.All)
        .addHeader(Header.AccessControlAllowMethods(Method.GET))
    }

  val robotsTxt =
    """User-agent: *
      |Disallow: /files/
      |Disallow: /listfiles/
      |""".stripMargin

  // Use the GAV PathCodecs from zio-mavencentral 0.8.0 instead of locally
  // re-defining them.
  private val groupId    = MavenCentral.Codecs.groupId
  private val artifactId = MavenCentral.Codecs.artifactId
  private val version    = MavenCentral.Codecs.version

  val artifactVersionPathCodec: PathCodec[MavenCentral.GroupArtifactVersion] =
    val base = artifactId / version
    base.transform(av => MavenCentral.GroupArtifactVersion(MavenCentral.GroupId("org.webjars"), av._1, av._2))(av => (av.artifactId, av.version))

  val groupArtifactVersionPathCodec: PathCodec[MavenCentral.GroupArtifactVersion] =
    MavenCentral.Codecs.groupArtifactVersion

  def addGroupId(gav: MavenCentral.GroupArtifactVersion, req: Request): Handler[Any, Nothing, (MavenCentral.GroupArtifactVersion, Request), Response] =
    val op = req.path.take(2)
    val path = op ++ gav.toPath
    Response.redirect(req.url.path(path), true).toHandler

  /**
   * Routes whose paths start with `/files/...`. These are the ones that
   * benefit from `GavCacheMiddleware`'s GAV-shaped 304 short-circuit and
   * stable cache validators, and these are the ones the strip/restore
   * brackets are tuned for.
   */
  val filesRoutes: Routes[FilesEnv, Response] =
    Routes(
      Method.GET / "files" / groupArtifactVersionPathCodec / trailing -> Handler.fromFunctionHandler[(MavenCentral.GroupArtifactVersion, Path, Request)](fileHandler),
      Method.OPTIONS / "files" / trailing -> fileOptionsHandler,
      Method.GET / "files" / "robots.txt" -> Handler.text(robotsTxt),
    )

  /**
   * Everything else — `/listfiles`, `/numfiles`, top-level `/robots.txt`,
   * the catch-all CORS preflight. These intentionally do **not** go
   * through the strip/restore brackets: the brackets unconditionally
   * re-prepend `/files` on the way back in, which would mangle every
   * non-`/files` path.
   */
  val otherRoutes: Routes[FilesEnv, Response] =
    Routes(
      Method.GET / "listfiles" / artifactVersionPathCodec -> Handler.fromFunctionHandler[(MavenCentral.GroupArtifactVersion, Request)](addGroupId),
      Method.GET / "listfiles" / groupArtifactVersionPathCodec -> Handler.fromFunctionHandler[(MavenCentral.GroupArtifactVersion, Request)](listFilesHandler),
      Method.GET / "numfiles" / artifactVersionPathCodec -> Handler.fromFunctionHandler[(MavenCentral.GroupArtifactVersion, Request)](addGroupId),
      Method.GET / "numfiles" / groupArtifactVersionPathCodec -> Handler.fromFunctionHandler[(MavenCentral.GroupArtifactVersion, Request)](numFilesHandler),
      Method.GET / "robots.txt" -> Handler.text(robotsTxt),
      Method.OPTIONS / trailing -> corsPreflightHandler,
    )

  val routes: Routes[FilesEnv, Response] =
    filesRoutes ++ otherRoutes

  def serverConfig(port: Int): Server.Config =
    Server.Config.default.port(port).copy(
      responseCompression = Some(Server.Config.ResponseCompressionConfig.default)
    )

  /** A server on `port`; 0 binds a free port (tests read it from `Server.install`). */
  def serverOn(port: Int): ZLayer[Any, Throwable, Server] =
    ZLayer.succeed(serverConfig(port)) >>> Server.live

  /** The server on `PORT` (set by Heroku); locally, without it, zio-http's default port. */
  val serverLayer: ZLayer[Any, Throwable, Server] =
    ZLayer.fromZIO(System.env("PORT")).flatMap: env =>
      serverOn(env.get.flatMap(_.toIntOption).fold(Server.Config.default.address.getPort)(identity))

  /**
   * `filesRoutes` wrapped in the strip → cache → restore bracket. Kept
   * separate from `otherRoutes` so the bracket only applies to paths
   * that actually start with `/files/`.
   */
  val cachedFilesRoutes: Routes[FilesEnv, Response] =
    filesRoutes
      @@ restoreFilesPrefix
      @@ GavCacheMiddleware.cacheHeaders()
      @@ GavCacheMiddleware.notModified()
      @@ stripFilesPrefix

  /**
   * Request headers included as structured log annotations.
   *
   * jsDelivr replaces `User-Agent` on origin fetches with its own
   * `jsdelivr-origin/...` value, and does not publicly document a header that
   * always carries the end-user UA. Keep that origin-facing value for
   * diagnostics, but also capture common proxy conventions when an upstream
   * chooses to provide them. Likewise, log the standard `Referer` and `Origin`
   * headers plus their common forwarded/original variants. Missing headers
   * simply produce no annotation, so we never manufacture client metadata.
   */
  private def customHeaderType(name: String): Header.HeaderTypeBase =
    Header.Custom(name, "").headerType

  val loggedRequestHeaders: Set[Header.HeaderTypeBase] = Set(
    Header.UserAgent,
    customHeaderType("X-Forwarded-User-Agent"),
    customHeaderType("X-Original-User-Agent"),
    Header.Referer,
    Header.Origin,
    customHeaderType("X-Forwarded-Referer"),
    customHeaderType("X-Original-Referer"),
    Header.IfNoneMatch,
    Header.IfModifiedSince,
  )

  val requestLogging: HandlerAspect[Any, Unit] =
    HandlerAspect.requestLogging(loggedRequestHeaders = loggedRequestHeaders)

  /**
   * The full HTTP app as deployed: `/files`-prefixed routes go through
   * `GavCacheMiddleware` (with the strip/restore bracket); everything
   * else routes directly. CORS and request logging wrap the whole thing.
   *
   * Tests should exercise this rather than `routes` when they want to
   * cover middleware behavior — the bug that produced the prod 308 loop
   * was invisible to tests that called `routes.runZIO` directly.
   */
  val app: Routes[FilesEnv, Response] =
    withClientAnnotations(
      (cachedFilesRoutes ++ otherRoutes)
        @@ corsMiddleware
        @@ requestLogging
    )

  /**
   * Annotates every log line of a request, including the forked upload's
   * `webjar_upload_started` / `webjar_downloaded` / `webjar_uploaded` lines,
   * with the client IP (the last `X-Forwarded-For` hop, which Heroku's router
   * adds) and User-Agent, so the source of uploads can be traced, and with the
   * router's `X-Request-ID`. A route's defect is logged here, by `sandbox`, so
   * that its line has them too; the server then finds a plain 500 and doesn't
   * log it again.
   */
  private def withClientAnnotations[Env](routes: Routes[Env, Response]): Routes[Env, Response] =
    routes.transform: handler =>
      Handler.scoped[Env]:
        Handler.fromFunctionZIO[Request]: request =>
          val ip = request.headers.get("X-Forwarded-For").flatMap(_.split(',').lastOption).map(_.trim).filter(_.nonEmpty)
            .orElse(request.remoteAddress.map(_.getHostAddress.nn))
          val ua = request.headers.get(Header.UserAgent.name)
          val requestId = request.headers.get("X-Request-ID")
          val annotations = requestId.map(LogAnnotation("request_id", _)).toList ++ ip.map(LogAnnotation("client_ip", _)).toList ++ ua.map(LogAnnotation("client_user_agent", _)).toList
          annotations match
            case head :: tail => ZIO.logAnnotate(head, tail*)(handler.sandbox.apply(request))
            case Nil          => handler.sandbox.apply(request)

  /** The server, with the object store as the only swappable piece (see `AppTest`). */
  def serve(objectStore: ZLayer[Any, Throwable, ObjectStore]): ZIO[Any, Throwable, Nothing] =
    (snapshotLogger.tapDefect(ZIO.logErrorCause("memory snapshots stopped", _)).forkDaemon *> Server.serve(app)).provide(
      serverLayer,
      Client.default.update(_ @@ ZClientAspect.requestLogging()),
      // repo1 is authoritative; Google's GCS copy serves immutable files (jars,
      // POMs) first so the bulk of the bytes stays off repo1, which throttles
      // our crawler-driven long-tail load with 403/429s. That is the library's
      // default mirror set and ordering.
      MavenCentral.MavenCentralRepo.live,
      objectStore,
      WebJarStore.layer,
    )

  override val run = serve(S3ObjectStore.fromEnv)
