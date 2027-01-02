import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.{GroupArtifactVersion, JarMeta, MavenCentralRepo, NotFoundError}
import zio.*
import zio.http.{Body, Client, Header, MediaType}
import zio.schema.{Schema, derived}
import zio.stream.{ZPipeline, ZStream}

import java.io.{File, IOException}
import java.time.{Instant, ZonedDateTime}
import java.util.UUID
import java.util.zip.ZipException

/** Where a webjar's files are read from. */
enum WebJarSource:
  /**
   * Fully extracted into the object store. `versionedLayout` is whether the
   * webjar's files live under `<artifactId>/<version>/` (most do), so the
   * common case costs one object-store request per file.
   */
  case Stored(gav: GroupArtifactVersion, jarMeta: JarMeta, versionedLayout: Boolean, store: ObjectStore, fileLists: FileLists)
  /** Staged on local disk while uploading; reads after it is retired go to the object store. */
  case Local(jar: StagedJar, store: ObjectStore, fileLists: FileLists)

  def webJar: GroupArtifactVersion =
    this match
      case Stored(gav, _, _, _, _) => gav
      case Local(jar, _, _)        => jar.gav

  def meta: JarMeta =
    this match
      case Stored(_, jarMeta, _, _, _) => jarMeta
      case Local(jar, _, _)            => jar.meta

  /** The same webjar read from the object store. */
  private def stored: WebJarSource =
    this match
      case s: Stored                    => s
      case Local(jar, store, fileLists) => Stored(jar.gav, jar.meta, versionedLayout = true, store, fileLists)

  /**
   * The jar entries a request path can map to, most likely first: webjars
   * put files either under `<artifactId>/<version>/` or directly under
   * `<artifactId>/`.
   */
  def candidates(file: String): List[String] =
    val withVersion    = s"${WebJarStore.webJarsPathPrefix}/${webJar.artifactId}/${webJar.version}/$file"
    val withoutVersion = s"${WebJarStore.webJarsPathPrefix}/${webJar.artifactId}/$file"
    this match
      case Stored(_, _, false, _, _) => List(withoutVersion, withVersion)
      case _                      => List(withVersion, withoutVersion)

  /**
   * A jar entry's bytes, or `None` if it doesn't exist. The stream is valid
   * while the scope is open. A stored webjar's first missing entry loads its
   * file list, which then answers later misses without object-store GETs.
   */
  def open(entryName: String): ZIO[Scope, Throwable, Option[ZStream[Any, Throwable, Byte]]] =
    this match
      case Stored(gav, _, _, store, fileLists) =>
        fileLists.contains(gav, entryName).flatMap:
          case Some(false) => ZIO.none
          case _ =>
            store.get(WebJarStore.fileKey(gav, entryName))
              .tap(found => fileLists.learn(gav).when(found.isEmpty))
              .map(_.map(_.body))
      case Local(jar, _, _) =>
        jar.hasEntry(entryName)
          .map(Option.when(_)(jar.streamEntry(entryName).catchAll:
            case _: StagedJar.Retired => ZStream.unwrapScoped(stored.open(entryName).someOrFail(java.nio.file.NoSuchFileException(entryName)))
            case e: IOException       => ZStream.fail(e)
          ))
          .catchAll:
            case _: StagedJar.Retired => stored.open(entryName)
            case e: IOException       => ZIO.fail(e)

  /**
   * Sorted names of the user-visible webjar files. Stored webjars stream the
   * list from the object store, so even a 150k-file webjar isn't
   * materialized in memory.
   */
  def fileNames: ZStream[Any, Throwable, String] =
    this match
      case Stored(gav, _, _, store, _) =>
        ZStream.unwrapScoped:
          store.get(WebJarStore.fileListKey(gav))
            .someOrFail(IllegalStateException(s"file list missing for stored $gav"))
            .map(_.body.via(ZPipeline.utf8Decode >>> ZPipeline.splitLines).filter(_.nonEmpty))
      case Local(jar, _, _) =>
        ZStream.unwrap:
          jar.entryNames(WebJarStore.isWebJarFile).map(names => ZStream.fromIterable(names.sorted)).catchAll:
            case _: StagedJar.Retired => ZIO.succeed(stored.fileNames)
            case e: IOException       => ZIO.fail(e)

/**
 * Per-GAV record written to the object store after every file of the
 * webjar (and its file list) has been uploaded. Its presence is what marks a
 * GAV as stored, so a partially-uploaded GAV (crash mid-upload) is simply
 * re-populated. Kept small: it's read once per GAV per process, often many
 * at once right after a restart; the file list is a separate object.
 *
 * `files` is only present in the original format, which embedded the whole
 * list (megabytes for big webjars). Those are rewritten into the small form
 * the first time they're read (see `WebJarStore.fromManifest`).
 */
final case class Manifest(
  lastModified: Option[ZonedDateTime],
  etag: Option[String],
  versionedLayout: Option[Boolean] = None,
  fileCount: Option[Int] = None,
  files: Option[List[String]] = None,
) derives Schema

/** Errors fetching a GAV that isn't stored yet. */
final case class UploadsBusy(gav: GroupArtifactVersion)
/** More than `maxUploadsPerHour` new GAVs were started in the last hour. */
final case class UploadsRateLimited(gav: GroupArtifactVersion)
final case class UpstreamCorrupt(gav: GroupArtifactVersion, sizeBytes: Long, reason: String)
final case class UpstreamUnavailable(gav: GroupArtifactVersion, cause: Throwable):
  def reason: String = String.valueOf(cause.getMessage)

type FetchError = NotFoundError | UpstreamCorrupt | UpstreamUnavailable

/**
 * Webjar file storage backed by an [[ObjectStore]].
 *
 * A request for a GAV that isn't stored yet takes an upload slot. A
 * background fiber owning the slot downloads the jar to local disk, the
 * request is served from that [[StagedJar]], and every webjar file is
 * uploaded to the object store. When the upload ends (manifest written, or
 * failure) the slot is released and the staged jar is retired, so local disk
 * holds at most `maxConcurrentUploads` jars. Requests for a GAV already in a
 * slot share it.
 *
 * Serving from a staged jar is cheap; the scarce resources are object-store
 * write throughput and heap. Every file upload, across all slots, takes one
 * of `maxConcurrentFileUploads` permits (bounding PUTs and blocking jar
 * reads) and, like every other whole-object read or write here, reserves its
 * size from `memoryKb` (bounding bytes held in memory) for as long as it
 * holds the bytes.
 *
 * A miss while every slot is in use fails with [[UploadsBusy]] rather than
 * queueing; stored GAVs are always served. Each upload costs one object-store
 * PUT per file, so at most `maxUploadsPerHour` new GAVs start per rolling
 * hour; past that a miss fails with [[UploadsRateLimited]]. A flood walking
 * versions that aren't stored yet otherwise turns directly into S3 cost.
 *
 * `stored` remembers which GAVs are in the object store (with their cache
 * metadata) so each GAV costs at most one manifest read per process. It is
 * bounded by the size of the webjars catalog (~83k versions), so it needs no
 * eviction. `absent` remembers GAVs whose manifest was missing: this process
 * is the only writer, so they stay missing until it uploads them, and a
 * crawler retrying a busy GAV doesn't cost an object-store read per retry.
 */
final case class WebJarStore(
  objects: ObjectStore,
  stagingDir: File,
  maxConcurrentUploads: Int,
  filePermits: Semaphore,
  memoryKb: Semaphore,
  legacyManifestPermits: Semaphore,
  stored: Ref[Map[GroupArtifactVersion, WebJarStore.StoredGav]],
  absent: Ref[Set[GroupArtifactVersion]],
  slots: Ref[Map[GroupArtifactVersion, Promise[FetchError, StagedJar]]],
  staged: Ref[Map[File, Long]],
  busyRejections: Ref[Long],
  maxUploadsPerHour: Int,
  uploadStarts: Ref[Chunk[Instant]],
  rateLimitedRejections: Ref[Long],
  fileLists: FileLists,
):
  import WebJarStore.*

  /** The source for a GAV if it's available without taking a new upload slot. */
  def known(gav: GroupArtifactVersion): ZIO[Any, Nothing, Option[WebJarSource]] =
    stored.get.map(_.get(gav)).flatMap:
      case Some(s) => ZIO.some(s.source(gav, objects, fileLists))
      case None =>
        slots.get.map(_.get(gav)).flatMap:
          case Some(staging) => staging.await.fold(_ => None, jar => Some(WebJarSource.Local(jar, objects, fileLists)))
          case None =>
            absent.get.map(_.contains(gav)).flatMap: knownAbsent =>
              if knownAbsent then ZIO.none else fromManifest(gav)

  /**
   * Take an upload slot for `gav` (or join the one already holding it) and
   * wait for its jar to be staged.
   */
  def fetch(gav: GroupArtifactVersion): ZIO[Client & MavenCentralRepo, FetchError | UploadsBusy | UploadsRateLimited, WebJarSource] =
    stored.get.map(_.get(gav)).flatMap:
      case Some(s) => ZIO.succeed(s.source(gav, objects, fileLists))
      case None =>
        Promise.make[FetchError, StagedJar].flatMap: mine =>
          slots.get.map(_.contains(gav)).flatMap: joining =>
            // Joining an upload already in progress is free; only new uploads count.
            if joining then ZIO.succeed(true) else tryStartUpload
          .flatMap:
            case false =>
              rateLimitedRejections.update(_ + 1) *>
                ZIO.logWarning(s"webjar_upload_rate_limited gav=$gav max_uploads_per_hour=$maxUploadsPerHour") *>
                ZIO.fail(UploadsRateLimited(gav))
            case true =>
              slots.modify: m =>
                m.get(gav) match
                  case Some(existing)                     => (Some(existing), m)
                  case None if m.size >= maxConcurrentUploads => (None, m)
                  case None                               => (Some(mine), m.updated(gav, mine))
          .flatMap:
            case None =>
              busyRejections.update(_ + 1) *> ZIO.fail(UploadsBusy(gav))
            case Some(staging) =>
              // The slot owner runs as a daemon so a requester being interrupted
              // can't leave the promise incomplete or the slot held.
              (ZIO.logInfo(s"webjar_upload_started gav=$gav") *> populate(gav, mine).forkDaemon).when(staging eq mine) *>
                staging.await.map(WebJarSource.Local(_, objects, fileLists))

  /** Records an upload start if fewer than `maxUploadsPerHour` started in the last hour. */
  private val tryStartUpload: UIO[Boolean] =
    Clock.instant.flatMap: now =>
      val cutoff = now.minusSeconds(3600)
      uploadStarts.modify: starts =>
        val recent = starts.filter(_.isAfter(cutoff))
        if recent.size < maxUploadsPerHour then (true, recent :+ now) else (false, recent)

  def uploadsLastHour: UIO[Int] =
    Clock.instant.flatMap(now => uploadStarts.get.map(_.count(_.isAfter(now.minusSeconds(3600)))))

  def rateLimitedCount: UIO[Long] = rateLimitedRejections.get

  def storedCount: UIO[Int]   = stored.get.map(_.size)
  def uploadingCount: UIO[Int] = slots.get.map(_.size)
  def stagedCount: UIO[Int]   = staged.get.map(_.size)
  def stagedBytes: UIO[Long]  = staged.get.map(_.values.sum)
  def busyCount: UIO[Long]    = busyRejections.get
  def absentCount: UIO[Int]   = absent.get.map(_.size)

  private def populate(gav: GroupArtifactVersion, staging: Promise[FetchError, StagedJar]): ZIO[Client & MavenCentralRepo, Nothing, Unit] =
    download(gav).exit
      .tap(staging.done(_))
      .flatMap:
        case Exit.Success(jar) =>
          upload(gav, jar)
            .catchAllCause(FailureLog.log(s"webjar upload failed gav=$gav", _))
            .ensuring(jar.retire)
        case Exit.Failure(cause) =>
          // Nonexistent GAVs (bad paths) can be requested without bound; don't remember them.
          absent.update(_ - gav).when(cause.failureOption.exists(_.isInstanceOf[NotFoundError]))
      .ensuring(slots.update(_ - gav))
      .unit

  private def download(gav: GroupArtifactVersion): ZIO[Client & MavenCentralRepo, FetchError, StagedJar] =
    // Unique per attempt: an earlier jar for the same GAV may still be open for readers.
    val file = File(stagingDir, s"${gav.toString.replace('/', '_')}-${UUID.randomUUID()}.jar")
    val attempt =
      for
        url      <- MavenCentral.jarUri(gav.groupId, gav.artifactId, gav.version).mapError:
                      case nf: NotFoundError => nf
                      case t: Throwable      => UpstreamUnavailable(gav, t)
        timed    <- MavenCentral.downloadJar(url, file).mapError(UpstreamUnavailable(gav, _)).timed
        size     <- ZIO.attemptBlockingIO(file.length()).orElseSucceed(0L)
        _        <- ZIO.logInfo(s"webjar_downloaded gav=$gav size_kb=${size / 1024} duration_ms=${timed._1.toMillis}")
        jar      <- StagedJar.open(gav, timed._2, file, staged.update(_ - file)).catchAll:
                      case e: ZipException =>
                        deleteFile(file) *> ZIO.fail(UpstreamCorrupt(gav, size, String.valueOf(e.getMessage)))
                      case e: IOException =>
                        deleteFile(file) *> ZIO.fail(UpstreamUnavailable(gav, e))
        _        <- staged.update(_.updated(file, size))
      yield jar
    // A corrupt download is usually a truncated transfer; retry a couple of times.
    attempt.retry(
      Schedule.recurs(corruptRetries).whileInput[FetchError]:
        case _: UpstreamCorrupt => true
        case _                  => false
    )
      .tapError(e => deleteFile(file) *> logDownloadFailure(gav, e))

  private def logDownloadFailure(gav: GroupArtifactVersion, e: FetchError): UIO[Unit] =
    e match
      case _: NotFoundError       => ZIO.logInfo(s"webjar not found gav=$gav")
      case e: UpstreamCorrupt     => ZIO.logWarning(s"webjar download corrupt gav=$gav size=${e.sizeBytes} reason=${e.reason}")
      case e: UpstreamUnavailable => FailureLog.log(s"webjar download failed gav=$gav", Cause.fail(e.cause))

  private def deleteFile(file: File): UIO[Unit] =
    ZIO.attemptBlockingIO(file.delete()).ignoreLogged

  private def fromManifest(gav: GroupArtifactVersion): UIO[Option[WebJarSource]] =
    readManifest(gav)
      .flatMap(ZIO.foreach(_)(upgradeIfLegacy(gav, _)))
      .tap:
        case Some(s) => stored.update(_.updated(gav, s))
        case None    => absent.update(a => (if a.size >= maxAbsent then Set.empty else a) + gav)
      .map(_.map(_.source(gav, objects, fileLists)))
      // An object-store outage degrades to the download path rather than failing requests.
      .catchAllCause(c => FailureLog.log(s"manifest read failed gav=$gav", c).as(None))

  /** Reads a manifest, reserving its size from the memory budget while it's held. */
  private def readManifest(gav: GroupArtifactVersion): Task[Option[Manifest]] =
    ZIO.scoped:
      objects.get(manifestKey(gav)).flatMap:
        case None => ZIO.none
        case Some(obj) =>
          val kb     = budgetKb(obj.contentLength.getOrElse(0L))
          val decode = memoryKb.withPermits(kb)(obj.body.runCollect.flatMap(b => Body.fromChunk(b).asJson[Manifest]))
          // The original format can be megabytes; only a few of those at a time.
          (if kb > smallManifestKb then legacyManifestPermits.withPermit(decode) else decode).asSome

  /** Rewrites an original-format manifest into a small one plus a separate file list. */
  private def upgradeIfLegacy(gav: GroupArtifactVersion, m: Manifest): Task[StoredGav] =
    m.files match
      case None =>
        ZIO.succeed(StoredGav(m.meta, m.versionedLayout.getOrElse(true)))
      case Some(files) =>
        val small = Manifest(m.lastModified, m.etag, Some(versionedLayout(gav, files)), Some(files.size))
        writeFileList(gav, files) *> writeManifest(gav, small) *>
          ZIO.logInfo(s"webjar_manifest_upgraded gav=$gav files=${files.size}").as(StoredGav(small.meta, small.versionedLayout.getOrElse(true)))

  private def writeFileList(gav: GroupArtifactVersion, files: Seq[String]): Task[Unit] =
    val bytes = files.mkString("", "\n", "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8)
    memoryKb.withPermits(budgetKb(bytes.length.toLong) * 2): // the joined String and its bytes
      filePermits.withPermit(objects.write(fileListKey(gav), bytes, Some(MediaType.text.plain)))

  private def writeManifest(gav: GroupArtifactVersion, m: Manifest): Task[Unit] =
    Body.json(m).asChunk.flatMap: json =>
      filePermits.withPermit(objects.write(manifestKey(gav), json.toArray, Some(MediaType.application.json)))

  private def upload(gav: GroupArtifactVersion, jar: StagedJar): Task[Unit] =
    def local[A](op: IO[StagedJar.Retired | IOException, A]): Task[A] =
      op.mapError:
        case r: StagedJar.Retired => IllegalStateException(s"staged jar retired during upload: ${r.gav}")
        case e: IOException       => e
    for
      entries  <- local(jar.entries(isWebJarFile)).map(_.sortBy(_.name))
      duration <- ZIO.foreachParDiscard(entries): entry =>
                    filePermits.withPermit:
                      memoryKb.withPermits(budgetKb(entry.size)):
                        local(jar.readEntry(entry.name))
                          .flatMap(bytes => objects.write(fileKey(gav, entry.name), bytes, contentType(entry.name)))
                  .withParallelism(perGavParallelism)
                  .timed
                  .map(_._1)
      names     = entries.map(_.name)
      layout    = versionedLayout(gav, names)
      _        <- writeFileList(gav, names)
      manifest  = Manifest(jar.meta.maybeLastModified, jar.meta.maybeEtag.map(_.renderedValue), Some(layout), Some(names.size))
      _        <- writeManifest(gav, manifest)
      _        <- stored.update(_.updated(gav, StoredGav(manifest.meta, layout)))
      _        <- absent.update(_ - gav)
      _        <- ZIO.logInfo(s"webjar_uploaded gav=$gav files=${names.size} duration_ms=${duration.toMillis}")
    yield ()

object WebJarStore:

  val webJarsPathPrefix = "META-INF/resources/webjars"

  /**
   * File uploads queued per uploading GAV. Waiting is cheap (a fiber, no
   * bytes); `maxConcurrentFileUploads` is what limits actual work.
   */
  private val perGavParallelism = 64

  /**
   * File uploads (entry read + PUT) in flight across all GAVs. Sized so the
   * S3 client's connection pool keeps plenty of headroom for reads; at ~20 ms
   * per same-region PUT this is several thousand PUTs/s.
   */
  private val maxConcurrentFileUploads = 128

  /**
   * GAVs being downloaded/served from staging/uploaded at once. Mostly bounds
   * staging disk and concurrent Maven Central downloads.
   */
  private val defaultMaxConcurrentUploads = 64

  /**
   * Heap reserved for whole objects held at once (file bytes being
   * uploaded, manifests being decoded, file lists being written), in KB.
   * Sized well under the 480 MB heap. An object bigger than the budget takes
   * all of it, so it still proceeds, alone.
   */
  private val memoryBudgetKb = 96 * 1024

  /** Manifests bigger than this are in the original (embedded file list) format. */
  private val smallManifestKb = 16

  /** Concurrent reads of original-format manifests, which can be megabytes. */
  private val maxConcurrentLegacyManifestReads = 2

  /**
   * Heap for cached file lists (see [[FileLists]]), separate from
   * `memoryBudgetKb`, which only covers objects in transit.
   */
  private val fileListCacheBytes = 32L * 1024 * 1024

  /** Permits to reserve for an object of `bytes`; at least 1, at most the whole budget. */
  def budgetKb(bytes: Long): Int =
    math.min(memoryBudgetKb.toLong, math.max(1L, (bytes + 1023) / 1024)).toInt

  /** Bound for `absent`; real webjar versions number ~83k, junk paths are unbounded. */
  private val maxAbsent = 200_000

  private val corruptRetries = 2

  def isWebJarFile(name: String): Boolean =
    name.startsWith(webJarsPathPrefix) && !name.endsWith("/")

  def fileKey(gav: GroupArtifactVersion, entryName: String): StoreKey =
    StoreKey(s"files/$gav/${entryName.stripPrefix(s"$webJarsPathPrefix/")}")

  def manifestKey(gav: GroupArtifactVersion): StoreKey =
    StoreKey(s"manifests/$gav.json")

  /** Newline-separated sorted jar entry names of the webjar's files. */
  def fileListKey(gav: GroupArtifactVersion): StoreKey =
    StoreKey(s"filelists/$gav.txt")

  private def contentType(name: String): Option[MediaType] =
    name.split('.').lastOption.flatMap(MediaType.forFileExtension)

  /** What the in-memory index keeps per stored GAV. */
  final case class StoredGav(meta: JarMeta, versionedLayout: Boolean):
    def source(gav: GroupArtifactVersion, objects: ObjectStore, fileLists: FileLists): WebJarSource =
      WebJarSource.Stored(gav, meta, versionedLayout, objects, fileLists)

  private def versionedLayout(gav: GroupArtifactVersion, files: Seq[String]): Boolean =
    val prefix = s"$webJarsPathPrefix/${gav.artifactId}/${gav.version}/"
    files.exists(_.startsWith(prefix))

  extension (m: Manifest)
    def meta: JarMeta = JarMeta(m.lastModified, m.etag.flatMap(Header.ETag.parse(_).toOption))

  /** A fresh staging directory, deleted (with anything left in it) when the scope closes. */
  val stagingDir: ZIO[Scope, Nothing, File] =
    ZIO.acquireRelease(
      ZIO.attemptBlockingIO(java.nio.file.Files.createTempDirectory("webjar-staging").nn.toFile).orDie
    )(dir =>
      ZIO.attemptBlockingIO:
        Option(dir.listFiles()).foreach(_.foreach(f => f.nn.delete()))
        dir.delete()
      .ignoreLogged
    )

  /** Default for `MAX_UPLOADS_PER_HOUR`. Normal days upload tens to a few hundred GAVs. */
  val defaultMaxUploadsPerHour = 600

  def make(
    objects: ObjectStore,
    stagingDir: File,
    maxConcurrentUploads: Int,
    maxConcurrentFileUploads: Int = maxConcurrentFileUploads,
    maxUploadsPerHour: Int = defaultMaxUploadsPerHour,
  ): UIO[WebJarStore] =
    for
      permits <- Semaphore.make(maxConcurrentFileUploads.toLong)
      memory  <- Semaphore.make(memoryBudgetKb.toLong)
      legacy  <- Semaphore.make(maxConcurrentLegacyManifestReads.toLong)
      stored  <- Ref.make(Map.empty[GroupArtifactVersion, StoredGav])
      absent  <- Ref.make(Set.empty[GroupArtifactVersion])
      slots   <- Ref.make(Map.empty[GroupArtifactVersion, Promise[FetchError, StagedJar]])
      staged  <- Ref.make(Map.empty[File, Long])
      busy    <- Ref.make(0L)
      starts  <- Ref.make(Chunk.empty[Instant])
      limited <- Ref.make(0L)
      lists   <- FileLists.make(objects, fileListCacheBytes, memory)
    yield WebJarStore(objects, stagingDir, maxConcurrentUploads, permits, memory, legacy, stored, absent, slots, staged, busy, maxUploadsPerHour, starts, limited, lists)

  /** Reads `MAX_UPLOADS_PER_HOUR` from the environment (Heroku config var). */
  val layer: ZLayer[ObjectStore, Config.Error, WebJarStore] =
    ZLayer.scoped:
      for
        objects   <- ZIO.service[ObjectStore]
        perHour   <- ZIO.config(Config.int("MAX_UPLOADS_PER_HOUR").withDefault(defaultMaxUploadsPerHour))
        _         <- ZIO.logInfo(s"webjar_store max_uploads_per_hour=$perHour")
        dir       <- stagingDir
        store     <- make(objects, dir, defaultMaxConcurrentUploads, maxUploadsPerHour = perHour)
      yield store
