import com.jamesward.zio_mavencentral.MavenCentral
import zio.*
import zio.http.{Client, MediaType}
import zio.test.*

object WebJarStoreSpec extends ZIOSpecDefault:

  private val gav = MavenCentral.gav("org.webjars", "jquery", "3.2.1")
  private val jqueryJs = s"${WebJarStore.webJarsPathPrefix}/jquery/3.2.1/jquery.js"

  private def awaitStored(store: WebJarStore): UIO[Unit] =
    store.storedCount.repeat(Schedule.recurUntil[Int](_ > 0) && Schedule.spaced(100.millis)).unit

  private def bytesOf(source: WebJarSource, entry: String): Task[Chunk[Byte]] =
    ZIO.scoped(source.open(entry).some.orElseFail(java.nio.file.NoSuchFileException(entry)).flatMap(_.runCollect))

  private def isStored(source: WebJarSource): Boolean =
    source match
      case _: WebJarSource.Stored => true
      case _: WebJarSource.Local  => false

  /** Download → serve locally → upload → served from the object store, including after a restart. */
  private def lifecycle =
    test("a fetched webjar is uploaded and then served from the object store, also by a fresh instance"):
      for
        store       <- ZIO.service[WebJarStore]
        objects     <- ZIO.service[ObjectStore]
        before      <- store.known(gav)
        local       <- store.fetch(gav)
        localBytes  <- bytesOf(local, jqueryJs)
        localNames  <- local.fileNames.runCollect
        _           <- awaitStored(store)
        stored      <- store.known(gav).some
        storedBytes <- bytesOf(stored, jqueryJs)
        storedNames <- stored.fileNames.runCollect
        // The staged jar is retired once stored; a source obtained before that
        // keeps working by reading from the object store.
        _           <- store.stagedCount.repeat(Schedule.recurUntil[Int](_ == 0) && Schedule.spaced(100.millis))
        afterRetire <- bytesOf(local, jqueryJs)
        missing     <- ZIO.scoped(stored.open(s"${WebJarStore.webJarsPathPrefix}/jquery/3.2.1/nope.js"))
        leftover    <- ZIO.attemptBlocking(Option(store.stagingDir.listFiles()).fold(0)(_.length))
        // A new instance (empty index, empty staging) must find the manifest.
        dir         <- WebJarStore.stagingDir
        restarted   <- WebJarStore.make(objects, dir, maxConcurrentUploads = 4)
        afterRestart <- restarted.known(gav)
      yield assertTrue(
        before.isEmpty,
        !isStored(local),
        isStored(stored),
        storedBytes == localBytes,
        storedNames == localNames,
        storedNames.contains(jqueryJs),
        afterRetire == localBytes,
        missing.isEmpty,
        leftover == 0,
        afterRestart.exists(isStored),
      )

  def spec = suite("WebJarStore")(
    suite("in-memory object store")(lifecycle)
      .provide(InMemoryObjectStore.layer, WebJarStore.layer, Client.default, MavenCentral.MavenCentralRepo.live, Scope.default),
    suite("Floci S3")(lifecycle)
      .provide(Floci.objectStore, WebJarStore.layer, Client.default, MavenCentral.MavenCentralRepo.live, Scope.default),
    suite("upload slots")(busy, sharedFilePermits, absentCache, legacyManifest)
      .provide(Client.default, MavenCentral.MavenCentralRepo.live, Scope.default),
    suite("file lists")(missingFilesSkipGets, fileListEviction)
      .provide(Client.default, MavenCentral.MavenCentralRepo.live, Scope.default),
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(2.minutes)

  /** Counts reads per key and tracks how many writes are in flight at once. */
  private final case class InstrumentedObjectStore(underlying: ObjectStore, reads: Ref[Map[StoreKey, Int]], inFlight: Ref[Int], maxInFlight: Ref[Int]) extends ObjectStore:
    def get(key: StoreKey) = reads.update(m => m.updated(key, m.getOrElse(key, 0) + 1)) *> underlying.get(key)
    def write(key: StoreKey, bytes: Array[Byte], contentType: Option[MediaType]) =
      ZIO.acquireReleaseWith(inFlight.updateAndGet(_ + 1).flatMap(n => maxInFlight.update(math.max(_, n))))(_ => inFlight.update(_ - 1)): _ =>
        underlying.write(key, bytes, contentType).delay(2.millis)

  private val instrumented =
    for
      memory <- InMemoryObjectStore.make
      reads  <- Ref.make(Map.empty[StoreKey, Int])
      now    <- Ref.make(0)
      max    <- Ref.make(0)
    yield InstrumentedObjectStore(memory, reads, now, max)

  private def sharedFilePermits =
    test("file uploads across all uploading GAVs share one concurrency limit"):
      for
        objects <- instrumented
        dir     <- WebJarStore.stagingDir
        store   <- WebJarStore.make(objects, dir, maxConcurrentUploads = 4, maxConcurrentFileUploads = 3)
        _       <- store.fetch(gav) <&> store.fetch(otherGav)
        _       <- store.storedCount.repeat(Schedule.recurUntil[Int](_ == 2) && Schedule.spaced(50.millis))
        max     <- objects.maxInFlight.get
      yield assertTrue(max <= 3, max >= 2)

  private def missingFilesSkipGets =
    test("after a stored webjar's first missing file, misses cost no object-store GETs"):
      def missing(n: Int) = s"${WebJarStore.webJarsPathPrefix}/jquery/3.2.1/spam-$n.php"
      def readsOf(objects: InstrumentedObjectStore, entry: String) =
        objects.reads.get.map(_.getOrElse(WebJarStore.fileKey(gav, entry), 0))
      for
        objects <- instrumented
        dir     <- WebJarStore.stagingDir
        store   <- WebJarStore.make(objects, dir, maxConcurrentUploads = 1)
        _       <- store.fetch(gav)
        _       <- awaitStored(store)
        stored  <- store.known(gav).some
        first   <- ZIO.scoped(stored.open(missing(0)))
        _       <- store.fileLists.loadedCount.repeat(Schedule.recurUntil[Int](_ == 1) && Schedule.spaced(20.millis))
        later   <- ZIO.foreach(1 to 5)(n => ZIO.scoped(stored.open(missing(n))))
        hit     <- bytesOf(stored, jqueryJs)
        reads0  <- readsOf(objects, missing(0))
        readsN  <- ZIO.foreach(1 to 5)(n => readsOf(objects, missing(n)))
        hitReads <- readsOf(objects, jqueryJs)
      yield assertTrue(first.isEmpty, later.forall(_.isEmpty), hit.nonEmpty, reads0 == 1, readsN.forall(_ == 0), hitReads == 1)

  private def fileListEviction =
    test("cached file lists are evicted least recently used, and an oversized list isn't cached"):
      val gavs = List("a", "b", "c", "d", "e").map(MavenCentral.gav("org.webjars", _, "1.0.0"))
      val big  = MavenCentral.gav("org.webjars", "big", "1.0.0")
      def names(g: MavenCentral.GroupArtifactVersion, n: Int) = (1 to n).map(i => s"${WebJarStore.webJarsPathPrefix}/${g.artifactId}/1.0.0/f$i.js")
      def entry(g: MavenCentral.GroupArtifactVersion) = s"${WebJarStore.webJarsPathPrefix}/${g.artifactId}/1.0.0/f1.js"
      def write(memory: ObjectStore, g: MavenCentral.GroupArtifactVersion, n: Int) =
        memory.write(WebJarStore.fileListKey(g), names(g, n).mkString("", "\n", "\n").getBytes.nn, None)
      def learned(lists: FileLists, g: MavenCentral.GroupArtifactVersion) =
        lists.learn(g) *> lists.contains(g, entry(g)).repeat(Schedule.recurUntil[Option[Boolean]](_.isDefined) && Schedule.spaced(20.millis))
      for
        memory  <- InMemoryObjectStore.make
        _       <- ZIO.foreachDiscard(gavs)(write(memory, _, 10))
        _       <- write(memory, big, 200)
        permits <- Semaphore.make(1024)
        // A ten-file list weighs about 630 bytes: room for four, not five.
        lists   <- FileLists.make(memory, 2600L, permits)
        _       <- ZIO.foreachDiscard(gavs.take(4))(learned(lists, _))
        _       <- lists.contains(gavs(0), entry(gavs(0)))
        _       <- learned(lists, gavs(4))
        cached  <- ZIO.foreach(gavs)(g => lists.contains(g, entry(g)))
        _       <- lists.learn(big) *> lists.loadedCount.repeat(Schedule.recurUntil[Int](_ == 5) && Schedule.spaced(20.millis))
        bigHas  <- lists.contains(big, entry(big))
        bytes   <- lists.loadedBytes
      yield assertTrue(cached == List(Some(true), None, Some(true), Some(true), Some(true)), bigHas.isEmpty, bytes <= 2600L)

  private def legacyManifest =
    test("an original-format manifest (embedded file list) is rewritten small, with a separate streamed file list"):
      val names = List(jqueryJs, s"${WebJarStore.webJarsPathPrefix}/jquery/3.2.1/jquery.min.js")
      val legacy = Manifest(None, Some("\"abc\""), files = Some(names))
      for
        memory   <- InMemoryObjectStore.make
        json     <- zio.http.Body.json(legacy).asChunk
        _        <- memory.write(WebJarStore.manifestKey(gav), json.toArray, None)
        dir      <- WebJarStore.stagingDir
        store    <- WebJarStore.make(memory, dir, maxConcurrentUploads = 1)
        source   <- store.known(gav)
        listed   <- ZIO.foreach(source)(_.fileNames.runCollect)
        rewritten <- memory.read(WebJarStore.manifestKey(gav)).some.flatMap(b => zio.http.Body.fromChunk(b).asJson[Manifest])
      yield assertTrue(
        source.exists(isStored),
        listed.contains(Chunk.fromIterable(names)),
        rewritten.files.isEmpty,
        rewritten.fileCount.contains(2),
        rewritten.versionedLayout.contains(true),
        rewritten.etag.contains("\"abc\""),
      )

  private def absentCache =
    test("a GAV seen missing isn't re-read from the object store until this instance uploads it"):
      for
        objects <- instrumented
        dir     <- WebJarStore.stagingDir
        store   <- WebJarStore.make(objects, dir, maxConcurrentUploads = 2)
        misses  <- ZIO.foreach(1 to 3)(_ => store.known(gav))
        reads   <- objects.reads.get.map(_.getOrElse(WebJarStore.manifestKey(gav), 0))
        _       <- store.fetch(gav)
        _       <- awaitStored(store)
        after   <- store.known(gav)
        absent  <- store.absentCount
      yield assertTrue(misses.forall(_.isEmpty), reads == 1, after.exists(isStored), absent == 0)

  private val otherGav = MavenCentral.gav("org.webjars", "bootstrap", "5.3.3")

  /** Writes wait for `gate`, so uploads keep their slots until the test opens it. */
  private final case class GatedObjectStore(underlying: ObjectStore, gate: Promise[Nothing, Unit]) extends ObjectStore:
    def get(key: StoreKey) = underlying.get(key)
    def write(key: StoreKey, bytes: Array[Byte], contentType: Option[MediaType]) =
      gate.await *> underlying.write(key, bytes, contentType)

  private def busy =
    test("a miss is rejected only when every slot is uploading; the uploading GAV is still served"):
      for
        memory    <- InMemoryObjectStore.make
        gate      <- Promise.make[Nothing, Unit]
        dir       <- WebJarStore.stagingDir
        store     <- WebJarStore.make(GatedObjectStore(memory, gate), dir, maxConcurrentUploads = 1)
        first     <- store.fetch(gav)
        rejected  <- store.fetch(otherGav).flip
        joined    <- store.fetch(gav)
        knownMid  <- store.known(gav)
        _         <- gate.succeed(())
        _         <- awaitStored(store)
        _         <- store.uploadingCount.repeat(Schedule.recurUntil[Int](_ == 0) && Schedule.spaced(100.millis))
        afterFree <- store.fetch(otherGav)
        busyTotal <- store.busyCount
      yield assertTrue(
        !isStored(first),
        rejected match
          case UploadsBusy(g) => g == otherGav
          case _              => false
        ,
        !isStored(joined),
        knownMid.exists(!isStored(_)),
        !isStored(afterFree),
        busyTotal == 1L,
      )
