package org.llm4s.vectorstore

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.lang.reflect.{ InvocationHandler, Proxy }
import java.sql.{ Connection, PreparedStatement, ResultSet, SQLException }
import scala.collection.mutable

class PgHnswSearchSpec extends AnyFlatSpec with Matchers {
  "atLeast" should "recognize versions supporting iterative scans" in {
    val cases = Seq(
      "0.8.0"        -> true,
      "0.10.1"       -> true,
      "1.0"          -> true,
      "0.10.0"       -> true,
      "0.8.0-dev"    -> true,
      "1"            -> true,
      "0.7.4"        -> false,
      "0"            -> false,
      ""             -> false,
      "abc"          -> false,
      (null: String) -> false
    )

    cases.foreach { case (version, expected) =>
      withClue(s"extversion = '$version': ") {
        PgHnswSearch.atLeast(version, 0, 8) shouldBe expected
      }
    }
  }

  "prepare" should "clamp the scan budget and enable relaxed scans on pgvector 0.8" in {
    Seq(1 -> 40, 40 -> 40, 41 -> 41, 500 -> 500, 1000 -> 1000, 5000 -> 1000).foreach { case (topK, budget) =>
      withClue(s"topK = $topK: ") {
        val jdbc = new RecordingJdbc(Some("0.8.0"))
        PgHnswSearch.prepare(jdbc.connection, topK)
        jdbc.settings.toList should contain theSameElementsAs List(
          "hnsw.ef_search"      -> budget.toString,
          "hnsw.iterative_scan" -> "relaxed_order"
        )
      }
    }
  }

  it should "set only the scan budget on older pgvector versions" in {
    assertBudgetOnly(new RecordingJdbc(Some("0.7.4")))
  }

  it should "set only the scan budget when the extension is absent" in {
    assertBudgetOnly(new RecordingJdbc(None))
  }

  it should "preserve the scan budget when the version query fails" in {
    assertBudgetOnly(new RecordingJdbc(throw new SQLException("version query failed")))
  }

  "PgHnswIndex.build" should "refuse more than 2,000 dimensions before pgvector 0.7, which has no halfvec" in {
    val options = PgHnswIndex.Build(m = 16, efConstruction = 64, concurrently = false)
    val refused = PgHnswIndex.build(new RecordingJdbc(Some("0.6.2")).connection, "vectors", 3072, options, "test")
    refused.left.map(_.message).left.getOrElse("") should include("pgvector 0.7 or later")
  }

  private def assertBudgetOnly(jdbc: RecordingJdbc): Unit = {
    PgHnswSearch.prepare(jdbc.connection, 75)
    jdbc.settings.toList shouldBe List("hnsw.ef_search" -> "75")
  }

  private class RecordingJdbc(version: => Option[String]) {
    val settings = mutable.ListBuffer.empty[(String, String)]

    val connection: Connection = proxy(classOf[Connection]) { (_, method, args) =>
      method.getName match {
        case "prepareStatement" => statement(args(0).toString)
        case other              => throw new AssertionError(s"Unexpected connection call: $other")
      }
    }

    private def statement(sql: String): PreparedStatement = {
      val bindings = mutable.Map.empty[Int, String]

      proxy(classOf[PreparedStatement]) { (_, method, args) =>
        method.getName match {
          case "setString" =>
            bindings.update(args(0).asInstanceOf[Int], args(1).asInstanceOf[String])
            null
          case "executeQuery" if sql.contains("set_config") =>
            settings += ((bindings(1), bindings(2)))
            rows(None)
          case "executeQuery" if sql.contains("extversion") => rows(version)
          case "close"                                      => null
          case other                                        => throw new AssertionError(s"Unexpected $other for $sql")
        }
      }
    }

    private def rows(value: Option[String]): ResultSet = {
      val remaining = value.iterator
      var current   = Option.empty[String]

      proxy(classOf[ResultSet]) { (_, method, _) =>
        method.getName match {
          case "next" =>
            current = remaining.nextOption()
            Boolean.box(current.isDefined)
          case "getString" => current.getOrElse(throw new AssertionError("No current row"))
          case "close"     => null
          case other       => throw new AssertionError(s"Unexpected result set call: $other")
        }
      }
    }

    private def proxy[A](interface: Class[A])(handler: InvocationHandler): A =
      interface.cast(Proxy.newProxyInstance(getClass.getClassLoader, Array(interface), handler))
  }
}
