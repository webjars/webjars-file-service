import com.jamesward.zio_mavencentral.MavenCentral.GroupArtifactVersion
import zio.*
import zio.stream.ZPipeline

import scala.collection.Searching
import scala.collection.immutable.ArraySeq

/**
 * Bounded in-memory cache of stored webjars' file lists, so requests for
 * files a webjar doesn't have are answered without object-store GETs.
 * Crawlers (e.g. SEO spam relayed through jsDelivr) request endless unique
 * junk paths under one GAV; without this each costs a GET per candidate key.
 *
 * A list is only loaded after the GAV's first missing-file GET, so GAVs that
 * only ever get valid requests cost nothing extra. Lists are evicted least
 * recently used once their estimated heap size passes `maxBytes`; a list over
 * `maxBytes / 4` isn't cached and that GAV keeps paying the GETs.
 */
final case class FileLists(objects: ObjectStore, maxBytes: Long, memoryKb: Semaphore, state: Ref[FileLists.State]):
  import FileLists.*

  /** Whether the stored webjar has `entryName`, or `None` if its list isn't loaded. */
  def contains(gav: GroupArtifactVersion, entryName: String): UIO[Option[Boolean]] =
    state.modify: s =>
      s.entries.get(gav) match
        case Some(Slot.Loaded(Listing.Names(names), weight, _)) =>
          val found = names.search(entryName.stripPrefix(prefix)) match
            case Searching.Found(_)          => true
            case Searching.InsertionPoint(_) => false
          (Some(found), s.touched(gav, Slot.Loaded(Listing.Names(names), weight, s.tick)))
        case _ => (None, s)

  /** Loads `gav`'s list in the background unless it's loaded or loading. */
  def learn(gav: GroupArtifactVersion): UIO[Unit] =
    state.modify(s => if s.entries.contains(gav) then (false, s) else (true, s.copy(entries = s.entries.updated(gav, Slot.Loading))))
      .flatMap(load(gav).flatMap(settle(gav, _)).forkDaemon.when(_))
      .unit

  def loadedCount: UIO[Int] = state.get.map(_.entries.values.count { case _: Slot.Loaded => true; case Slot.Loading => false })
  def loadedBytes: UIO[Long] = state.get.map(_.weight)

  private def load(gav: GroupArtifactVersion): UIO[Option[Listing]] =
    ZIO.scoped:
      objects.get(WebJarStore.fileListKey(gav)).flatMap:
        case None => ZIO.none
        case Some(obj) =>
          val size = obj.contentLength.getOrElse(Long.MaxValue)
          if size > maxBytes / 4 then ZIO.some(Listing.TooBig)
          else
            // The decoded lines plus the array briefly hold about twice the bytes.
            memoryKb.withPermits(WebJarStore.budgetKb(size) * 2L):
              obj.body.via(ZPipeline.utf8Decode >>> ZPipeline.splitLines)
                .filter(_.nonEmpty)
                .map(_.stripPrefix(prefix))
                .runCollect
                .map(lines => Some(Listing.Names(ArraySeq.unsafeWrapArray(lines.toArray.sorted))))
    .catchAllCause(c => ZIO.logWarningCause(s"file list read failed gav=$gav", c).as(None))

  /** Records a load result (forgetting failures so they're retried) and evicts down to `maxBytes`. */
  private def settle(gav: GroupArtifactVersion, result: Option[Listing]): UIO[Unit] =
    state.update: s =>
      result match
        case None => s.removed(gav)
        case Some(listing) =>
          val w = weightOf(listing)
          if w > maxBytes / 4 then s.touched(gav, Slot.Loaded(Listing.TooBig, weightOf(Listing.TooBig), s.tick)).evictTo(maxBytes)
          else s.touched(gav, Slot.Loaded(listing, w, s.tick)).evictTo(maxBytes)

object FileLists:

  private val prefix = s"${WebJarStore.webJarsPathPrefix}/"

  enum Listing:
    /** Entry names without the `META-INF/resources/webjars/` prefix, sorted. */
    case Names(sorted: ArraySeq[String])
    case TooBig

  enum Slot:
    case Loading
    case Loaded(listing: Listing, weight: Long, lastUsed: Long)

  final case class State(entries: Map[GroupArtifactVersion, Slot], weight: Long, tick: Long):
    def weightAt(gav: GroupArtifactVersion): Long =
      entries.get(gav) match
        case Some(Slot.Loaded(_, w, _)) => w
        case _                          => 0L

    def touched(gav: GroupArtifactVersion, slot: Slot.Loaded): State =
      State(entries.updated(gav, slot), weight - weightAt(gav) + slot.weight, tick + 1)

    def removed(gav: GroupArtifactVersion): State =
      State(entries - gav, weight - weightAt(gav), tick)

    @scala.annotation.tailrec
    final def evictTo(max: Long): State =
      if weight <= max then this
      else
        val oldest = entries.collect { case (g, Slot.Loaded(_, _, used)) => g -> used }.minByOption(_._2)
        oldest match
          case Some((g, _)) => removed(g).evictTo(max)
          case None         => this

  /** Rough heap size: each name's bytes plus String, byte array and slot overhead. */
  private def weightOf(listing: Listing): Long =
    listing match
      case Listing.Names(names) => names.iterator.map(_.length.toLong + 48L).sum + 16L
      case Listing.TooBig       => 64L

  def make(objects: ObjectStore, maxBytes: Long, memoryKb: Semaphore): UIO[FileLists] =
    Ref.make(State(Map.empty, 0L, 0L)).map(FileLists(objects, maxBytes, memoryKb, _))
