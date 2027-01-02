package org.llm4s.agent.memory

import java.time.Instant

/**
 * Filter criteria for memory recall.
 *
 * MemoryFilters are composable predicates that can be combined
 * to create complex filtering logic for memory retrieval.
 */
sealed trait MemoryFilter {

  /**
   * Test if a memory matches this filter.
   * @param memory The memory to test
   * @return True if the memory matches the filter criteria, False otherwise
   */
  def matches(memory: Memory): Boolean

  /**
   * Combine this filter with another using AND logic.
   * @param other The other filter to combine with
   * @return A new MemoryFilter that matches if both filters match
   */
  def and(other: MemoryFilter): MemoryFilter =
    MemoryFilter.And(this, other)

  /**
   * Combine this filter with another using OR logic.
   * @param other The other filter to combine with
   * @return A new MemoryFilter that matches if either filter matches
   */
  def or(other: MemoryFilter): MemoryFilter =
    MemoryFilter.Or(this, other)

  /**
   * Negate this filter.
   * @return A new MemoryFilter that matches if this filter does not match
   */
  def not: MemoryFilter =
    MemoryFilter.Not(this)

  /**
   * Alias for `and`.
   */
  def &&(other: MemoryFilter): MemoryFilter = and(other)

  /**
   * Alias for `or`.
   */
  def ||(other: MemoryFilter): MemoryFilter = or(other)

  /**
   * Alias for `not`.
   */
  def unary_! : MemoryFilter = not
}

object MemoryFilter {

  /**
   * Match all memories (no filtering).
   */
  case object All extends MemoryFilter {
    def matches(memory: Memory): Boolean = true
  }

  /**
   * Match no memories.
   */
  case object None extends MemoryFilter {
    def matches(memory: Memory): Boolean = false
  }

  /**
   * Filter by memory type.
   */
  final case class ByType(memoryType: MemoryType) extends MemoryFilter {
    def matches(memory: Memory): Boolean =
      memory.memoryType == memoryType
  }

  /**
   * Filter by multiple memory types (OR logic).
   */
  final case class ByTypes(memoryTypes: Set[MemoryType]) extends MemoryFilter {
    def matches(memory: Memory): Boolean =
      memoryTypes.contains(memory.memoryType)
  }

  /**
   * Filter by metadata key-value pair.
   */
  final case class ByMetadata(key: String, value: String) extends MemoryFilter {
    def matches(memory: Memory): Boolean =
      memory.metadata.get(key).contains(value)
  }

  /**
   * Filter by metadata key existence.
   */
  final case class HasMetadata(key: String) extends MemoryFilter {
    def matches(memory: Memory): Boolean =
      memory.metadata.contains(key)
  }

  /**
   * Filter by metadata key containing substring.
   */
  final case class MetadataContains(key: String, substring: String) extends MemoryFilter {
    def matches(memory: Memory): Boolean =
      memory.metadata.get(key).exists(_.contains(substring))
  }

  /**
   * Filter by entity ID.
   */
  final case class ByEntity(entityId: EntityId) extends MemoryFilter {
    def matches(memory: Memory): Boolean =
      memory.metadata.get("entity_id").contains(entityId.value)
  }

  /**
   * Filter by conversation ID.
   */
  final case class ByConversation(conversationId: String) extends MemoryFilter {
    def matches(memory: Memory): Boolean =
      memory.metadata.get("conversation_id").contains(conversationId)
  }

  /**
   * Filter by timestamp range.
   */
  final case class ByTimeRange(
    after: Option[Instant] = scala.None,
    before: Option[Instant] = scala.None
  ) extends MemoryFilter {
    def matches(memory: Memory): Boolean = {
      val afterOk  = after.forall(t => memory.timestamp.isAfter(t) || memory.timestamp.equals(t))
      val beforeOk = before.forall(t => memory.timestamp.isBefore(t) || memory.timestamp.equals(t))
      afterOk && beforeOk
    }
  }

  /**
   * The memories that come after `(timestamp, id)` in recall order - newest first, then by id, descending: older than
   * `timestamp`, or as old with a smaller id. A keyset cursor (#3040): a page read with `recall` ends at its last
   * memory, and this filter gives the next page, skipping no memory that shares the last one's time. Ids compare by
   * their UTF-8 bytes, as the SQL stores order them.
   */
  final case class Preceding(timestamp: Instant, id: MemoryId) extends MemoryFilter {
    def matches(memory: Memory): Boolean =
      memory.timestamp.isBefore(timestamp) ||
        (memory.timestamp.equals(timestamp) && MemoryFilter.compareIds(memory.id, id) < 0)
  }

  /** Ids in recall's tie order: by their UTF-8 bytes, as SQLite (`BINARY`) and PostgreSQL (`COLLATE "C"`) sort them. */
  private[memory] def compareIds(a: MemoryId, b: MemoryId): Int =
    java.util.Arrays.compareUnsigned(
      a.value.getBytes(java.nio.charset.StandardCharsets.UTF_8),
      b.value.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    )

  /** Recall order: newest first, then by id, descending. */
  private[memory] val RecallOrder: Ordering[Memory] = new Ordering[Memory] {
    def compare(x: Memory, y: Memory): Int = {
      val byTime = y.timestamp.compareTo(x.timestamp)
      if (byTime != 0) byTime else compareIds(y.id, x.id)
    }
  }

  /**
   * Filter by minimum importance score.
   */
  final case class MinImportance(threshold: Double) extends MemoryFilter {
    def matches(memory: Memory): Boolean =
      memory.importance.exists(_ >= threshold)
  }

  /**
   * Filter by content containing substring.
   */
  final case class ContentContains(substring: String, caseSensitive: Boolean = false) extends MemoryFilter {
    def matches(memory: Memory): Boolean =
      if (caseSensitive) {
        memory.content.contains(substring)
      } else {
        memory.content.toLowerCase(java.util.Locale.ROOT).contains(substring.toLowerCase(java.util.Locale.ROOT))
      }
  }

  /**
   * Combine two filters with AND logic.
   */
  final case class And(left: MemoryFilter, right: MemoryFilter) extends MemoryFilter {
    // the whole chain of And, left to right, read without recursion: MemoryFilter.all over 10,000 filters is a chain
    // 10,000 deep (#4685)
    def matches(memory: Memory): Boolean =
      if (!left.isInstanceOf[And] && !right.isInstanceOf[And]) left.matches(memory) && right.matches(memory)
      else MemoryFilter.operands(this, and = true).forall(_.matches(memory))
  }

  /**
   * Combine two filters with OR logic.
   */
  final case class Or(left: MemoryFilter, right: MemoryFilter) extends MemoryFilter {
    // the whole chain of Or, left to right, read without recursion (#4685)
    def matches(memory: Memory): Boolean =
      if (!left.isInstanceOf[Or] && !right.isInstanceOf[Or]) left.matches(memory) || right.matches(memory)
      else MemoryFilter.operands(this, and = false).exists(_.matches(memory))
  }

  /**
   * Negate a filter.
   */
  final case class Not(filter: MemoryFilter) extends MemoryFilter {
    // a run of Not, counted without recursion (#4685)
    def matches(memory: Memory): Boolean = {
      val (inner, nots) = MemoryFilter.unwrapped(this)
      if (nots % 2 == 0) inner.matches(memory) else !inner.matches(memory)
    }
  }

  /**
   * Custom filter using a predicate function.
   */
  final case class Custom(predicate: Memory => Boolean) extends MemoryFilter {
    def matches(memory: Memory): Boolean =
      predicate(memory)
  }

  // Convenience constructors

  /**
   * Filter for conversation memories only.
   */
  def conversations: MemoryFilter = ByType(MemoryType.Conversation)

  /**
   * Filter for entity memories only.
   */
  def entities: MemoryFilter = ByType(MemoryType.Entity)

  /**
   * Filter for knowledge memories only.
   */
  def knowledge: MemoryFilter = ByType(MemoryType.Knowledge)

  /**
   * Filter for user fact memories only.
   */
  def userFacts: MemoryFilter = ByType(MemoryType.UserFact)

  /**
   * Filter for task memories only.
   */
  def tasks: MemoryFilter = ByType(MemoryType.Task)

  /**
   * Filter for memories after a given time.
   */
  def after(instant: Instant): MemoryFilter = ByTimeRange(after = Some(instant))

  /**
   * Filter for memories before a given time.
   */
  def before(instant: Instant): MemoryFilter = ByTimeRange(before = Some(instant))

  /**
   * Filter for memories within a time range.
   */
  def between(start: Instant, end: Instant): MemoryFilter =
    ByTimeRange(after = Some(start), before = Some(end))

  /**
   * Filter for memories from a specific conversation.
   */
  def forConversation(conversationId: String): MemoryFilter =
    ByConversation(conversationId)

  /**
   * Filter for memories about a specific entity.
   */
  def forEntity(entityId: EntityId): MemoryFilter =
    ByEntity(entityId)

  /**
   * Filter for memories with minimum importance.
   */
  def important(minScore: Double = 0.5): MemoryFilter =
    MinImportance(minScore)

  /**
   * Combine multiple filters with AND logic.
   */
  def all(filters: MemoryFilter*): MemoryFilter =
    filters.reduceOption(_ && _).getOrElse(All)

  /**
   * Combine multiple filters with OR logic.
   */
  def any(filters: MemoryFilter*): MemoryFilter =
    filters.reduceOption(_ || _).getOrElse(None)

  /**
   * The operands of the chain of `And` (or of `Or`) at the top of `filter`, left to right, found with a list of the
   * filters still to read, never by recursion (#4685).
   */
  private[memory] def operands(filter: MemoryFilter, and: Boolean): Vector[MemoryFilter] = {
    val found   = Vector.newBuilder[MemoryFilter]
    var pending = List(filter)
    while (pending.nonEmpty) {
      val next = pending.head
      pending = pending.tail
      next match {
        case And(left, right) if and => pending = left :: right :: pending
        case Or(left, right) if !and => pending = left :: right :: pending
        case operand                 => found += operand
      }
    }
    found.result()
  }

  /** The filter under a run of `Not`, and how many there are, counted without recursion. */
  private[memory] def unwrapped(filter: MemoryFilter): (MemoryFilter, Int) = {
    var inner = filter
    var nots  = 0
    while (inner.isInstanceOf[Not]) {
      inner = inner.asInstanceOf[Not].filter
      nots += 1
    }
    (inner, nots)
  }

  /** The filters in `filter` that are not `And`, `Or` or `Not`, left to right, found without recursion. */
  private[memory] def leaves(filter: MemoryFilter): Vector[MemoryFilter] = {
    val found   = Vector.newBuilder[MemoryFilter]
    var pending = List(filter)
    while (pending.nonEmpty) {
      val next = pending.head
      pending = pending.tail
      next match {
        case And(left, right) => pending = left :: right :: pending
        case Or(left, right)  => pending = left :: right :: pending
        case Not(inner)       => pending = inner :: pending
        case leaf             => found += leaf
      }
    }
    found.result()
  }

  /** The depth up to which [[balanced]] returns a filter as it is. */
  private[memory] val BalancedDepth: Int = 64

  /**
   * `filter`, as deep as a store's recursive narrowing to SQL can take (#4685). A filter at most [[BalancedDepth]]
   * deep is returned as it is; a deeper one has each chain of `And` (and of `Or`) rebuilt as a balanced tree of the
   * same filters in the same order, and a `Not` of a `Not` dropped. Both match the same memories.
   */
  private[memory] def balanced(filter: MemoryFilter): MemoryFilter =
    if (depth(filter) <= BalancedDepth) filter else rebalanced(filter)

  private def depth(filter: MemoryFilter): Int = {
    var deepest = 0
    var pending = List(filter -> 1)
    while (pending.nonEmpty) {
      val (next, at) = pending.head
      pending = pending.tail
      deepest = math.max(deepest, at)
      next match {
        case And(left, right) => pending = (left -> (at + 1)) :: (right -> (at + 1)) :: pending
        case Or(left, right)  => pending = (left -> (at + 1)) :: (right -> (at + 1)) :: pending
        case Not(inner)       => pending = (inner -> (at + 1)) :: pending
        case _                =>
      }
    }
    deepest
  }

  private def rebalanced(filter: MemoryFilter): MemoryFilter = filter match {
    case _: And => tree(operands(filter, and = true).map(rebalanced), And(_, _))
    case _: Or  => tree(operands(filter, and = false).map(rebalanced), Or(_, _))
    case _: Not =>
      val (inner, nots) = unwrapped(filter)
      if (nots % 2 == 0) rebalanced(inner) else Not(rebalanced(inner))
    case leaf => leaf
  }

  private def tree(operands: Vector[MemoryFilter], join: (MemoryFilter, MemoryFilter) => MemoryFilter): MemoryFilter =
    if (operands.size == 1) operands.head
    else {
      val (left, right) = operands.splitAt(operands.size / 2)
      join(tree(left, join), tree(right, join))
    }
}
