package org.llm4s.agent.graph.postgres

import org.llm4s.agent.graph.{ RelayFrame, RelayRoute, RelaySettings }

import java.security.SecureRandom
import scala.collection.mutable
import scala.concurrent.duration.*

/**
 * One notification of [[PostgresLiveRelay]]: a relayed frame, or a part of one that is too long for a notification, whose
 * payload "must be shorter than 8000 bytes" in PostgreSQL's default configuration (RFC 0015, section 8).
 *
 * In front of the text stands what puts the parts together again, in plain: a version, the frame's route, a random id of
 * the group of parts, and which of how many this is. It says nothing of the run, its claim or who sent it. The text is
 * the frame's envelope as JSON with every character past ASCII escaped, so a character is a byte in any encoding a
 * database has, and a payload never holds the NUL that PostgreSQL refuses.
 */
final private[postgres] case class RelayPart(route: RelayRoute, group: String, index: Int, count: Int, text: String):

  /** What is sent: `1:<route>:<group>:<index>:<count>:<text>`. */
  def payload: String = s"${RelayPart.Version}:${route.value}:$group:$index:$count:$text"

private[postgres] object RelayPart:

  private val Version = "1"

  /** The longest text of one part: with what stands in front of it, well under 8000 bytes. */
  val MaxText: Int = 7000

  private val random = new SecureRandom()
  private val Form   = "(?s)1:([0-9a-f]{16}):([0-9a-f]{16}):([0-9]{1,6}):([0-9]{1,6}):(.+)".r

  /** `frame` in as few parts as it takes, in the order to send them. */
  def of(frame: RelayFrame): Vector[RelayPart] =
    val texts = ujson.write(frame.envelope, escapeUnicode = true).grouped(MaxText).toVector
    val bytes = new Array[Byte](8)
    random.nextBytes(bytes)
    val group = org.llm4s.util.Hex.of(bytes)
    texts.zipWithIndex.map((text, i) => RelayPart(frame.route, group, i + 1, texts.size, text))

  /** The part a notification's payload holds; `None` for what this build did not write. */
  def parse(payload: String): Option[RelayPart] = payload match
    case Form(hex, group, index, count, text) if text.length <= MaxText =>
      for
        route <- RelayRoute.parse(hex).toOption
        (i, n) = (index.toInt, count.toInt)
        if 1 <= i && i <= n
      yield RelayPart(route, group, i, n, text)
    case _ => None

/**
 * Puts the parts of frames together as they come. The listener's thread is the only one to use it.
 *
 * Anyone who can write to the channel can send parts, so what is kept is bounded: a group longer than any frame a run
 * sends is refused, one not complete within `holdFor` is let go when the next part comes, and past a bound the oldest are.
 * Each part counts for more than its text, or parts of one character would take many times what the bound says.
 * A frame lost so is counted by the next frame of its run, as every lost one is.
 *
 * @param holdFor how long the first part of a frame waits for the rest
 * @param longest the most characters a frame a run sends takes
 */
final private[postgres] class RelayParts(holdFor: FiniteDuration, longest: Long, nanoTime: () => Long):
  import RelayParts.*

  private val groups = mutable.LinkedHashMap.empty[String, Group] // oldest first
  private var kept   = 0L

  private val maxCount = (longest + RelayPart.MaxText - 1) / RelayPart.MaxText
  private val maxKept  = longest * MaxLongestKept

  /** What the incomplete frames held count for: their characters, and [[RelayParts.PartOverhead]] for each part. */
  def held: Long = kept

  /** How many frames are incomplete. */
  def incomplete: Int = groups.size

  /** The text of the frame that `part` completes, if it does. */
  def add(part: RelayPart): Option[String] =
    val now = nanoTime()
    while groups.headOption.exists((_, oldest) => now - oldest.since > holdFor.toNanos) do drop(groups.head._1)
    if part.count > maxCount then None
    else if part.count == 1 then Some(part.text)
    else
      val group = groups.getOrElseUpdate(part.group, new Group(part.route, part.count, now))
      // one that does not fit its group was not sent with it; one that came already changes nothing
      if group.route == part.route && group.count == part.count && !group.texts.contains(part.index) then
        group.texts(part.index) = part.text
        kept += part.text.length + PartOverhead
      if group.texts.size == group.count then
        val text = (1 to group.count).iterator.map(group.texts).mkString
        drop(part.group)
        Some(text)
      else
        while kept > maxKept do drop(groups.head._1)
        None

  private def drop(id: String): Unit =
    groups.remove(id).foreach(group => kept -= group.texts.valuesIterator.map(_.length.toLong + PartOverhead).sum)

private[postgres] object RelayParts:

  /** What a part takes beside its text, in characters, roughly: its group, its id and its place in two maps. */
  val PartOverhead: Int = 512

  /** How many frames of the longest kind are kept incomplete, at most. */
  private val MaxLongestKept = 8

  final private class Group(val route: RelayRoute, val count: Int, val since: Long):
    val texts = mutable.Map.empty[Int, String]

  /**
   * The most characters a frame takes under `settings`: its events' JSON is at most the larger of the two byte bounds,
   * [[RelayPart]] escapes a character of 2 bytes as 6, sealing adds a third, and the ids beside the events have room.
   */
  def longest(settings: RelaySettings): Long =
    (math.max(settings.maxFrameBytes, settings.maxEventBytes).toLong + Beside) * 4

  private val Beside = 8 * 1024
