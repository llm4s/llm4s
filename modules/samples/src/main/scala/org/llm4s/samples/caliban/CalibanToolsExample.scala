package org.llm4s.samples.caliban

import _root_.caliban.{ GraphQL, RootResolver, graphQL }
import _root_.caliban.schema.Annotations.GQLDescription
import _root_.caliban.schema.ArgBuilder.auto.*
import _root_.caliban.schema.Schema
import _root_.caliban.schema.Schema.auto.*
import org.llm4s.agent.{ Agent, AgentResult, AgentStatus }
import org.llm4s.agent.graph.middleware.ApprovalMiddleware
import org.llm4s.agent.graph.toolloop.ApprovalRequest
import org.llm4s.caliban.{ CalibanOptions, CalibanTools }
import org.llm4s.llmconnect.model.ToolMessage
import org.llm4s.testkit.{ Reply, ScriptedLLMClient }
import org.llm4s.toolapi.ToolRegistry
import org.llm4s.types.Result

/**
 * A small in-process Caliban book catalog API exposed to an agent in both modes of `llm4s-caliban`
 * (docs/guide/caliban-tools.md):
 *
 *   1. Field tools derived from Caliban's introspection schema (`get_book`, `add_book`), with the mutation gated behind
 *      `allowMutations = true` and `ApprovalMiddleware`.
 *   2. A single `graphql_query` tool with `maxDepth` and `maxCost` limits, showing a too-deep query refused as a tool
 *      error before any resolver runs.
 *
 * The model is scripted (`ScriptedLLMClient`), so the example needs no API key and no network.
 *
 * A `main` method, not `extends App`: the tools run on the agent's threads, and an `App` object's fields are set in its
 * static initialiser, which those threads would wait on while `main` waits for them.
 *
 * {{{
 * sbt "samples/runMain org.llm4s.samples.caliban.CalibanToolsExample"
 * }}}
 */
object CalibanToolsExample {

  final case class Book(
    id: String,
    title: String,
    year: Int,
    author: () => Author
  )

  final case class Author(
    id: String,
    name: String,
    books: () => List[Book]
  )

  given Schema[Any, Author] = Schema.gen
  given Schema[Any, Book]   = Schema.gen

  final case class BookArgs(@GQLDescription("The book identifier") id: String)
  final case class AddBookArgs(title: String, year: Int, authorName: String)

  final case class Queries(
    @GQLDescription("Look up a book by id")
    book: BookArgs => Option[Book],
    @GQLDescription("Total number of books")
    bookCount: () => Int
  )

  final case class Mutations(
    @GQLDescription("Add a book to the catalog")
    addBook: AddBookArgs => Book
  )

  final case class CalibanRun(
    fieldModeResult: AgentResult,
    approvalRequests: Vector[ApprovalRequest],
    queryModeResult: AgentResult,
    refusedQueryError: Option[String]
  )

  def buildApi(): GraphQL[Any] = {
    @volatile var stored: List[Book] = Nil
    val ada: Author                  = Author("a1", "Ada Lovelace", () => stored.filter(_.id == "b1"))
    stored = List(Book("b1", "Notes on the Analytical Engine", 1843, () => ada))

    val queries = Queries(
      book = args => stored.find(_.id == args.id),
      bookCount = () => stored.size
    )
    val mutations = Mutations(
      addBook = args => {
        val id     = s"b${stored.size + 1}"
        val author = Author(s"a-$id", args.authorName, () => stored.filter(_.id == id))
        val added  = Book(id, args.title, args.year, () => author)
        stored = stored :+ added
        added
      }
    )
    graphQL(RootResolver(queries, mutations))
  }

  def run(): Result[CalibanRun] = {
    val api = buildApi()

    // Mode 1: one tool per selected query/mutation field (mutations opt-in + approval-gated)
    val getBook   = CalibanTools.query("get_book", "book")
    val addBook   = CalibanTools.mutation("add_book", "addBook")
    val fieldOpts = CalibanOptions.default.withAllowMutations(true)
    val gated     = CalibanTools.requiringApproval(getBook, addBook)
    val approval  = new ApprovalMiddleware(call => Option.when(gated(call.spec.name))("adds a book"))

    val fieldModel = ScriptedLLMClient.sequence(
      Reply.toolCall("get_book", """{"id":"b1"}"""),
      Reply.toolCall("add_book", """{"title":"Programming in Scala","year":2021,"authorName":"Martin Odersky"}"""),
      Reply.text("Looked up b1 and added Programming in Scala.")
    )

    def approveAll(agent: Agent, result: AgentResult): Result[(AgentResult, Vector[ApprovalRequest])] =
      result.status match {
        case AgentStatus.Suspended(suspension) =>
          val requests = suspension.approvals.map(_._2)
          agent
            .resume(result.threadId, suspension.approvals.map((id, _) => result.approve(id)).toMap)
            .map(_ -> requests)
        case _ => Right(result -> Vector.empty)
      }

    // Mode 2: single graphql_query tool with read-only default and depth/cost limits
    val queryOpts = CalibanOptions.default.withMaxDepth(2).withMaxCost(10.0)
    val queryModel = ScriptedLLMClient.sequence(
      Reply.toolCall("graphql_query", """{"query":"query { book(id: \"b1\") { author { books { title } } } }"}"""),
      Reply.toolCall("graphql_query", """{"query":"query { bookCount }"}"""),
      Reply.text("There are 2 books in the catalog.")
    )

    for {
      fieldReg    <- CalibanTools.registry(api, fieldOpts, getBook, addBook)
      fieldAgent  <- Agent.builder("catalog-fields", fieldModel).withTools(fieldReg).withMiddleware(approval).build()
      firstTurn   <- fieldAgent.run("Inspect b1 and add Programming in Scala.")
      fieldDone   <- approveAll(fieldAgent, firstTurn)
      graphqlTool <- CalibanTools.queryTool(api, queryOpts)
      queryReg    <- ToolRegistry.of(Seq(graphqlTool))
      queryAgent  <- Agent.builder("catalog-query", queryModel).withTools(queryReg).build()
      queryDone   <- queryAgent.run("How many books are in the catalog?")
    } yield CalibanRun(
      fieldDone._1,
      fieldDone._2,
      queryDone,
      queryModel.calls.lift(1).flatMap(_.messages.collectFirst { case t: ToolMessage => t.content })
    )
  }

  def main(args: Array[String]): Unit =
    run() match {
      case Right(result) =>
        result.approvalRequests.foreach(req => println(s"Approving: $req"))
        println(s"Field mode answer: ${result.fieldModeResult.answer.getOrElse("(none)")}")
        println(s"Refused query error: ${result.refusedQueryError.getOrElse("(none)")}")
        println(s"Query mode answer: ${result.queryModeResult.answer.getOrElse("(none)")}")
      case Left(error) =>
        println(s"Failed: ${error.message}")
    }
}
