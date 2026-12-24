package org.llm4s.knowledgegraph.storage

import java.nio.file.Files

/** [[GraphStoreContract]] against [[InMemoryGraphStore]]. */
class InMemoryGraphStoreContractSpec extends GraphStoreContract {
  override protected def storeName: String                         = "InMemoryGraphStore"
  override protected def withStore(body: GraphStore => Unit): Unit = body(new InMemoryGraphStore())
}

/** [[GraphStoreContract]] against [[JsonGraphStore]], each test on its own file. */
class JsonGraphStoreContractSpec extends GraphStoreContract {
  override protected def storeName: String = "JsonGraphStore"
  override protected def withStore(body: GraphStore => Unit): Unit = {
    val dir      = Files.createTempDirectory("llm4s-graph-contract-")
    val jsonPath = dir.resolve("test.json")
    try body(new JsonGraphStore(jsonPath))
    finally {
      Files.deleteIfExists(jsonPath)
      Files.deleteIfExists(dir)
    }
  }
}

/**
 * [[GraphStoreContract]] against a store that keeps every default of [[GraphStore]] (`upsertAll`, `queryPage`,
 * `loadPage`, `findByName`, `schema`), so the defaults pass the contract a store author inherits (#2976).
 */
class DefaultMethodsGraphStoreContractSpec extends GraphStoreContract {
  override protected def storeName: String = "GraphStore defaults"
  override protected def withStore(body: GraphStore => Unit): Unit = body(
    new OnlyAbstractMethods(new InMemoryGraphStore())
  )
}

/** Implements only `GraphStore`'s abstract methods, by delegation, so every default method is the trait's. */
class OnlyAbstractMethods(underlying: GraphStore) extends GraphStore {
  import org.llm4s.knowledgegraph.{ Edge, Graph, Node }
  import org.llm4s.types.Result
  override def upsertNode(node: Node): Result[Unit]      = underlying.upsertNode(node)
  override def upsertEdge(edge: Edge): Result[Unit]      = underlying.upsertEdge(edge)
  override def getNode(id: String): Result[Option[Node]] = underlying.getNode(id)
  override def getNeighbors(nodeId: String, direction: Direction): Result[Seq[EdgeNodePair]] =
    underlying.getNeighbors(nodeId, direction)
  override def query(filter: GraphFilter): Result[Graph] = underlying.query(filter)
  override def traverse(startId: String, config: TraversalConfig): Result[Seq[Node]] =
    underlying.traverse(startId, config)
  override def deleteNode(id: String): Result[Unit] = underlying.deleteNode(id)
  override def deleteEdge(source: String, target: String, relationship: String): Result[Unit] =
    underlying.deleteEdge(source, target, relationship)
  override def loadAll(): Result[Graph]    = underlying.loadAll()
  override def stats(): Result[GraphStats] = underlying.stats()
}
