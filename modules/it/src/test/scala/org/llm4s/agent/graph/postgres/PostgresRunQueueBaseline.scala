package org.llm4s.agent.graph.postgres

import org.llm4s.agent.AgentId
import org.llm4s.agent.graph.{ TenantId, ThreadId }
import org.llm4s.agent.service.{ BusyThreadPolicy, EntryOutcome, QueuedInput, RunQueue, Submission, TakeRequest }
import org.llm4s.types.Result

import java.time.OffsetDateTime
import java.time.ZoneOffset
import scala.concurrent.duration.*
import scala.util.Using

private[postgres] object PostgresRunQueueBaseline:
  private enum Workload:
    case Wide, Deep, Mixed

    def thread(index: Int): Int = this match
      case Wide  => index
      case Deep  => if index < 5000 then 0 else index
      case Mixed => index / 4

  private def checked[A](result: Result[A]): A =
    result.fold(error => throw new IllegalStateException(error.message), identity)

  private def timed[A](operation: => A): (A, Long) =
    val start = System.nanoTime()
    val value = operation
    (value, System.nanoTime() - start)

  private def report(label: String, samples: Vector[Long]): Unit =
    val sorted = samples.sorted
    def percentile(percent: Int): Double =
      sorted(((percent.toLong * sorted.size + 99L) / 100L).toInt - 1) / 1000000.0
    println(
      f"$label count=${sorted.size}%d p50=${percentile(50)}%.3f ms " +
        f"p95=${percentile(95)}%.3f ms p99=${percentile(99)}%.3f ms"
    )

  private def explain(schema: String, agent: AgentId): Unit =
    val sql = Sql.queueRankedCandidates(PostgresSchema.Tables(schema), past = false)
    PgCheckpointerDb.withConnection { connection =>
      Using.resource(connection.prepareStatement(s"EXPLAIN (ANALYZE, BUFFERS) $sql")) { statement =>
        statement.setQueryTimeout(60)
        val agents = connection.createArrayOf("text", Array[AnyRef](agent.value))
        Using.resource(
          new AutoCloseable:
            def close(): Unit = agents.free()
        ) { _ =>
          val now = OffsetDateTime.now(ZoneOffset.UTC)
          statement.setArray(1, agents)
          statement.setArray(2, agents)
          statement.setObject(3, now)
          statement.setObject(4, now)
          statement.setLong(5, 0L)
          statement.setObject(6, now)
          Using.resource(statement.executeQuery())(rows => while rows.next() do println(rows.getString(1)))
        }
      }
    }

  private def run(workload: Workload, entries: Int, rounds: Int, workers: Int, history: Int): Unit =
    val schema = PgCheckpointerDb.freshSchema()
    val agent  = checked(AgentId.of("queue-baseline"))
    def seed(queue: RunQueue): Vector[Long] =
      Vector.tabulate(entries) { index =>
        val thread = workload.thread(index)
        val submission = Submission(
          ThreadId(s"bench-$thread"),
          agent,
          QueuedInput.query("benchmark"),
          policy = BusyThreadPolicy.Enqueue,
          maxOpenPerThread = 5000
        )
          .withTenantId(TenantId(s"tenant-${thread % 20}"))
          .withPriority(if workload == Workload.Deep && thread == 0 then 2 else thread % 3)
        timed(checked(queue.submit(submission)))._2
      }

    Using.resource(
      new AutoCloseable:
        def close(): Unit = PgCheckpointerDb.execute(s"""DROP SCHEMA IF EXISTS "$schema" CASCADE""")
    ) { _ =>
      val store = PgCheckpointerDb.store(PostgresCheckpointerConfig(schema = schema), maxPoolSize = workers)
      Using.resource(
        new AutoCloseable:
          def close(): Unit = store.close()
      ) { _ =>
        val queue          = store.runQueue
        val historyRequest = TakeRequest("history", Set(agent), 60.seconds)
        (0 until history).foreach { index =>
          val submission = Submission(ThreadId(s"history-$index"), agent, QueuedInput.query("benchmark"))
            .withTenantId(TenantId(s"tenant-${index % 20}"))
          val _ = checked(queue.submit(submission))
          val leased = checked(queue.take(historyRequest))
            .getOrElse(throw new IllegalStateException("Expected a lease while seeding history"))
          val _ = checked(queue.close(leased.lease, EntryOutcome.Done(None, None)))
        }
        val enqueues = seed(queue)
        PgCheckpointerDb.execute(s"""ANALYZE "$schema".checkpoint_queue_entries""")
        println(s"$workload entries=$entries historical=$history workers=$workers rounds=$rounds")
        explain(schema, agent)
        val requests = Vector.tabulate(workers)(index => TakeRequest(s"worker-$index", Set(agent), 60.seconds))

        def round(): Vector[(Long, Long)] =
          val leases = ox
            .parLimit(workers)(requests.map { request => () =>
              val (leased, elapsed) = timed(checked(queue.take(request)))
              (leased.getOrElse(throw new IllegalStateException("Expected a lease")), elapsed)
            })
            .toVector
          require(leases.map(_._1.entry.id).distinct.size == workers, "Two workers leased the same entry")
          leases.map { (leased, takeTime) =>
            val (_, closeTime) = timed(checked(queue.close(leased.lease, EntryOutcome.Done(None, None))))
            (takeTime, closeTime)
          }

        val _       = round()
        val samples = Vector.fill(rounds)(round()).flatten
        report("enqueue", enqueues)
        report("take", samples.map(_._1))
        report("close", samples.map(_._2))
      }
    }

  def main(args: Array[String]): Unit =
    require(PgCheckpointerDb.enabled, "Set POSTGRES_TEST_ENABLED=true and use a disposable PostgreSQL database")
    require(args.length == 5, "Expected workload (Wide, Deep, Mixed), entries, rounds, workers, historical entries")
    val workload = Workload.valueOf(args(0))
    val entries  = args(1).toInt
    val rounds   = args(2).toInt
    val workers  = args(3).toInt
    val history  = args(4).toInt
    require(entries > 0 && rounds > 0 && workers >= 1 && workers <= 16, "Invalid benchmark sizes")
    require(history >= 0, "Historical entry count must be non-negative")
    val independentThreads = workload match
      case Workload.Wide  => entries.toLong
      case Workload.Deep  => (entries.toLong - 5000L).max(0L) + 1L
      case Workload.Mixed => (entries.toLong + 3L) / 4L
    require(independentThreads >= (rounds.toLong + 1L) * workers, "Not enough threads for all takes")
    run(workload, entries, rounds, workers, history)
