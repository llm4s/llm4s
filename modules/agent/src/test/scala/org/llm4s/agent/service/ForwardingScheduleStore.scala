package org.llm4s.agent.service

import org.llm4s.agent.graph.{ TenantId, ThreadId }

import java.time.Instant
import scala.concurrent.duration.FiniteDuration

/** A [[ScheduleStore]] passing every call to `to`: a spec overrides the calls it changes. */
private[agent] class ForwardingScheduleStore(to: ScheduleStore) extends ScheduleStore {
  def now                                                      = to.now
  def create(s: Schedule, next: Instant, max: Int)             = to.create(s, next, max)
  def update(s: Schedule, next: Option[Instant])               = to.update(s, next)
  def delete(t: Option[TenantId], id: ScheduleId)              = to.delete(t, id)
  def schedule(t: Option[TenantId], id: ScheduleId)            = to.schedule(t, id)
  def firings(t: Option[TenantId], id: ScheduleId, limit: Int) = to.firings(t, id, limit)
  def due(redriveAfter: FiniteDuration, limit: Int)            = to.due(redriveAfter, limit)
  def settle(f: Firing, o: FiringOutcome)                      = to.settle(f, o)
  def threadsToDelete(limit: Int)                              = to.threadsToDelete(limit)
  def threadDeleted(f: Firing)                                 = to.threadDeleted(f)
  def reclaim(lifetime: FiniteDuration, limit: Int)            = to.reclaim(lifetime, limit)
  def schedules(t: Option[TenantId], th: Option[ThreadId], after: Option[ScheduleId], limit: Int) =
    to.schedules(t, th, after, limit)
  def claim(s: Schedule, fireAt: Instant, next: Instant, th: ThreadId, missed: Int) =
    to.claim(s, fireAt, next, th, missed)
}
