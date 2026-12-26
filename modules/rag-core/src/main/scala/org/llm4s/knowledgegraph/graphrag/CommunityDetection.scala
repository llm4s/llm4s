package org.llm4s.knowledgegraph.graphrag

import scala.collection.mutable

/**
 * Splits a weighted undirected graph into communities: groups with more weight inside them than their nodes' degrees
 * would give by chance (modularity). It is the local-moving phase of the Louvain method, followed by the guarantee
 * Leiden adds to it, that every community is connected. [[GraphRAG]] runs it once per level of its hierarchy, each
 * time on the communities of the level before.
 *
 * Label propagation, which this replaces, gives a node the commonest label among its neighbours and breaks a tie by
 * the smallest label. It never weighs how many neighbours a node would have by chance, so a small label spreads over a
 * single bridging edge and takes in the next group (#651).
 */
private[graphrag] object CommunityDetection {

  /**
   * The communities of `nodes`, each non-empty, connected and in the order of `nodes`, ordered by their first node.
   *
   * The result depends on the order of `nodes`, which is the order they are visited in, but not on the order of
   * `links`. Gains are compared as whole numbers, so no rounding decides a tie: a node stays where it is unless
   * another community is strictly better, and of equally good ones it joins the one numbered lowest.
   *
   * @param nodes The nodes, without repeats
   * @param links Pairs with the weight between them, in either direction. The weights of a repeated pair add up; a pair
   *              of a node with itself is weight inside that node. A link to a node outside `nodes` is left out.
   * @param maxPasses The most times every node is visited; it stops earlier once no node moves
   */
  def partition[A](nodes: Vector[A], links: Iterable[(A, A, Long)], maxPasses: Int): Vector[Vector[A]] = {
    val network = Network(nodes, links)
    network.connectedParts(network.localMoving(maxPasses)).map(_.map(nodes))
  }

  /**
   * `groups` (a partition of `nodes`, each group connected, as [[partition]] gives them) with every group of fewer than
   * `minSize` nodes folded into the group linked to it that gains modularity most (or loses it least), again and again
   * until it has `minSize` nodes or no link to another group. Only a connected part of the graph smaller than
   * `minSize` is left a small group. The result is ordered by first node, each group in the order of `nodes`.
   */
  def foldSmall[A](
    nodes: Vector[A],
    links: Iterable[(A, A, Long)],
    groups: Vector[Vector[A]],
    minSize: Int
  ): Vector[Vector[A]] = {
    val index = nodes.zipWithIndex.toMap
    Network(nodes, links).fold(groups.map(_.map(index)), minSize).map(_.map(nodes))
  }

  /**
   * @param neighbours For each node, its neighbours other than itself with the weight between them
   * @param degree For each node, the weight of its links, the weight inside it counted twice
   */
  final private class Network(neighbours: Vector[Map[Int, Long]], degree: Vector[Long]) {

    private val twiceTotal = degree.sum

    /** The community of each node, from every node alone, moving one node at a time to where modularity gains most. */
    def localMoving(maxPasses: Int): Vector[Int] = {
      val community       = Array.range(0, degree.size)
      val communityDegree = degree.toArray

      // Modularity's gain from adding `node` to a community it has `weight` to, times a positive constant. Each
      // product is at most `twiceTotal` squared, which a Long holds up to a total weight of 1.5 billion.
      def gain(node: Int, weight: Long, to: Int): Long =
        weight * twiceTotal - degree(node) * communityDegree(to)

      def visit(node: Int): Boolean = {
        val from    = community(node)
        val weights = neighbours(node).toSeq.groupMapReduce { case (n, _) => community(n) }(_._2)(_ + _)
        communityDegree(from) -= degree(node)
        val stay = gain(node, weights.getOrElse(from, 0L), from)
        val (to, _) = weights.toSeq.sortBy(_._1).foldLeft(from -> stay) { case ((best, bestGain), (other, weight)) =>
          val otherGain = gain(node, weight, other)
          if (otherGain > bestGain) other -> otherGain else best -> bestGain
        }
        communityDegree(to) += degree(node)
        community(node) = to
        to != from
      }

      // `count`, not `exists`: a pass visits every node, whether or not an earlier one moved
      Iterator.continually(degree.indices.count(visit)).take(maxPasses).find(_ == 0): Unit
      community.toVector
    }

    /** `groups` with each group smaller than `minSize` folded into a linked one, as [[foldSmall]] describes. */
    def fold(groups: Vector[Vector[Int]], minSize: Int): Vector[Vector[Int]] = {
      val groupOf = new Array[Int](degree.size)
      groups.zipWithIndex.foreach { case (group, i) => group.foreach(groupOf(_) = i) }
      val members     = groups.map(group => mutable.ArrayBuffer.from(group)).toArray
      val groupDegree = groups.map(_.iterator.map(degree).sum).toArray
      // the weight between each pair of groups, once in each direction
      val between = Array.fill(groups.size)(mutable.Map.empty[Int, Long].withDefaultValue(0L))
      for {
        node          <- degree.indices
        (other, link) <- neighbours(node)
        if groupOf(node) != groupOf(other)
      } between(groupOf(node))(groupOf(other)) += link

      val folded = Array.fill(groups.size)(false)
      val small  = mutable.Queue.from(groups.indices.filter(members(_).size < minSize))
      while (small.nonEmpty) {
        val group = small.dequeue()
        if (!folded(group) && members(group).size < minSize && between(group).nonEmpty) {
          // as in local moving: compared as whole numbers, and of equally good groups the one numbered lowest
          val (into, _) =
            between(group).toSeq.sortBy(_._1).foldLeft(-1 -> Long.MinValue) { case ((best, bestGain), (other, link)) =>
              val gain = link * twiceTotal - groupDegree(group) * groupDegree(other)
              if (gain > bestGain) other -> gain else best -> bestGain
            }
          members(into) ++= members(group)
          groupDegree(into) += groupDegree(group)
          between(group).foreach { case (other, link) =>
            between(other).remove(group)
            if (other != into) {
              between(into)(other) += link
              between(other)(into) += link
            }
          }
          between(group).clear()
          members(group).clear()
          folded(group) = true
          if (members(into).size < minSize) small.enqueue(into)
        }
      }
      groups.indices.filterNot(folded).map(i => members(i).sorted.toVector).sortBy(_.head).toVector
    }

    /**
     * The connected parts of each community. A node that joined two parts of a community may have left it since, and a
     * split along no link only raises modularity.
     */
    def connectedParts(community: Vector[Int]): Vector[Vector[Int]] = {
      val seen = mutable.BitSet.empty

      def partOf(first: Int): Vector[Int] = {
        val part  = mutable.ArrayBuffer(first)
        val queue = mutable.Queue(first)
        while (queue.nonEmpty)
          neighbours(queue.dequeue()).keysIterator
            .filter(n => community(n) == community(first) && seen.add(n))
            .foreach { n =>
              part += n
              queue.enqueue(n)
            }
        part.sorted.toVector
      }

      // one node at a time: a node is looked at only once the parts of all before it are known
      community.indices.iterator.flatMap(first => Option.when(seen.add(first))(partOf(first))).toVector
    }
  }

  private object Network {
    def apply[A](nodes: Vector[A], links: Iterable[(A, A, Long)]): Network = {
      val index      = nodes.zipWithIndex.toMap
      val neighbours = Vector.fill(nodes.size)(mutable.Map.empty[Int, Long].withDefaultValue(0L))
      val degree     = Array.fill(nodes.size)(0L)
      for {
        (a, b, weight) <- links
        i              <- index.get(a)
        j              <- index.get(b)
      } {
        degree(i) += weight
        degree(j) += weight
        if (i != j) {
          neighbours(i)(j) += weight
          neighbours(j)(i) += weight
        }
      }
      new Network(neighbours.map(_.toMap), degree.toVector)
    }
  }
}
