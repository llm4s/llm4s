package org.llm4s.knowledgegraph.graphrag

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Random

class CommunityDetectionSpec extends AnyFlatSpec with Matchers {

  import CommunityDetection.partition

  private type Link = (String, String, Long)

  private def links(pairs: (String, String)*): Seq[Link] = pairs.map { case (a, b) => (a, b, 1L) }

  /** Newman's modularity of `parts`, written out from its definition over every pair of nodes. */
  private def modularity(nodes: Vector[String], links: Seq[Link], parts: Vector[Vector[String]]): Double = {
    val weight = links.flatMap { case (a, b, w) => Seq((a, b) -> w, (b, a) -> w) }.groupMapReduce(_._1)(_._2)(_ + _)
    val degree = nodes.map(n => n -> nodes.map(m => weight.getOrElse((n, m), 0L)).sum.toDouble).toMap
    val total  = degree.values.sum
    parts
      .map(p =>
        (for {
          a <- p
          b <- p
        } yield weight.getOrElse((a, b), 0L) - degree(a) * degree(b) / total).sum
      )
      .sum / total
  }

  private def allPartitions(nodes: List[String]): Iterator[Vector[Vector[String]]] = nodes match {
    case Nil => Iterator(Vector.empty)
    case head :: tail =>
      allPartitions(tail).flatMap { parts =>
        Iterator(parts :+ Vector(head)) ++ parts.indices.iterator.map(i => parts.updated(i, parts(i) :+ head))
      }
  }

  "partition" should "be empty for no nodes, and leave nodes with no link alone" in {
    partition(Vector.empty[String], Nil, maxPasses = 8) shouldBe Vector.empty
    partition(Vector("a", "b"), Nil, maxPasses = 8) shouldBe Vector(Vector("a"), Vector("b"))
  }

  it should "leave out a link to an unknown node, and not join a node to others for its weight in itself" in {
    partition(Vector("a", "b"), links("a" -> "x", "x" -> "b", "a" -> "a"), maxPasses = 8) shouldBe
      Vector(Vector("a"), Vector("b"))
  }

  it should "add up the weights of a repeated pair, in either direction" in {
    // a square: the heavier pair of opposite sides decides which two pairs it splits into
    val square = links("a" -> "b", "b" -> "c", "c" -> "d", "d" -> "a")
    val nodes  = Vector("a", "b", "c", "d")
    partition(nodes, square ++ links("b" -> "a", "d" -> "c"), 8) shouldBe Vector(Vector("a", "b"), Vector("c", "d"))
    partition(nodes, square ++ links("c" -> "b", "a" -> "d"), 8) shouldBe Vector(Vector("a", "d"), Vector("b", "c"))
  }

  it should "come close to the best modularity of any partition of a small graph" in {
    val nodes = Vector("a", "b", "c", "d", "e", "f", "g")
    val ratios = (0 until 60).flatMap { seed =>
      val random = new Random(seed)
      val some = nodes.combinations(2).filter(_ => random.nextDouble() < 0.4).toSeq.map { pair =>
        (pair(0), pair(1), 1L + random.nextInt(3))
      }
      val best = if (some.isEmpty) 0.0 else allPartitions(nodes.toList).map(modularity(nodes, some, _)).max
      Option.when(best > 1e-9) {
        val found = modularity(nodes, some, partition(nodes, some, maxPasses = 8))
        withClue(s"seed $seed: ")(found should be <= best + 1e-9)
        found / best
      }
    }
    // one level of a greedy method: not always the best, but near it
    ratios.sum / ratios.size should be > 0.9
  }

  it should "split a community that the node joining its parts has left" in {
    // a and b each join hub, and hub then leaves them for z, the heavier link
    partition(Vector("a", "b", "hub", "z"), Seq(("a", "hub", 1L), ("b", "hub", 3L), ("hub", "z", 8L)), 1) shouldBe
      Vector(Vector("a"), Vector("b"), Vector("hub", "z"))

    // the same with no node left to move: 4 and 16 are linked only to 27, which is with 10
    val weightInside =
      Seq(4 -> 3L, 10 -> 4L, 15 -> 4L, 16 -> 3L, 19 -> 5L, 20 -> 5L, 21 -> 1L, 23 -> 3L, 26 -> 5L, 29 -> 4L, 30 -> 2L)
        .map { case (n, w) => (n, n, w) }
    val parts =
      partition(Vector.range(0, 31), weightInside ++ Seq((4, 27, 1L), (10, 22, 4L), (10, 27, 5L), (16, 27, 1L)), 8)
    parts.filter(p => p.contains(4) || p.contains(16)) shouldBe Vector(Vector(4), Vector(16))
  }

  it should "give every node one community, connected, with its nodes and the communities in the order of the nodes" in {
    (0 until 300).foreach { seed =>
      val random = new Random(seed)
      val nodes  = random.shuffle((0 until 14).map(i => s"n$i").toVector)
      val some = nodes.combinations(2).filter(_ => random.nextDouble() < 0.2).toSeq.map { pair =>
        (pair(0), pair(1), 1L + random.nextInt(9))
      }
      val parts = partition(nodes, some, maxPasses = 8)
      withClue(s"seed $seed: ") {
        parts.flatten.sorted shouldBe nodes.sorted
        parts.foreach(p => p shouldBe p.sortBy(nodes.indexOf))
        parts.map(p => nodes.indexOf(p.head)) shouldBe sorted
        parts.foreach { p =>
          val inside = some.filter { case (a, b, _) => p.contains(a) && p.contains(b) }
          // joining the ends of each link in turn leaves one group exactly when the part is connected
          inside.foldLeft(p.map(Set(_))) { case (groups, (a, b, _)) =>
            val (touched, rest) = groups.partition(g => g(a) || g(b))
            rest :+ touched.flatten.toSet
          } should have size 1
        }
      }
    }
  }

  it should "find the groups of a large graph in linear passes" in {
    // 2,000 cliques of 10 in a ring: a cost quadratic in the communities or the edges would take minutes
    val groups = (0 until 2000).map(g => (0 until 10).map(i => f"g$g%04d-$i").toVector).toVector
    val inside = groups.flatMap(_.combinations(2).map(p => (p(0), p(1), 1L)))
    val ring   = groups.indices.map(i => (groups(i)(9), groups((i + 1) % groups.size)(0), 1L))
    partition(groups.flatten, inside ++ ring, maxPasses = 8) shouldBe groups
  }
}
