package org.llm4s.caliban

import _root_.caliban.{ GraphQL, RootResolver, graphQL }
import _root_.caliban.schema.{ ArgBuilder, Schema }
import _root_.caliban.schema.Annotations.{ GQLDefault, GQLDescription }
import _root_.caliban.schema.ArgBuilder.auto.*
import _root_.caliban.schema.Schema.auto.*
import _root_.caliban.wrappers.CostEstimation.GQLCost
import zio.ZIO
import zio.stream.ZStream

import java.util.concurrent.atomic.AtomicInteger

/** Small Book/Author Caliban GraphQL API used by the `llm4s-caliban` specs. */
object Fixtures {

  enum Genre {
    case FICTION, SCIFI, TECHNICAL
  }

  given Schema[Any, Genre] = Schema.gen
  given ArgBuilder[Genre]  = ArgBuilder.gen

  final case class Author(
    id: String,
    name: String,
    @GQLDescription("Books written by this author")
    books: () => List[Book]
  )

  final case class Book(
    id: String,
    title: String,
    year: Int,
    rating: Double,
    inStock: Boolean,
    genre: Genre,
    author: () => Author
  )

  @GQLDescription("Filter criteria for searching books")
  final case class BookFilter(
    @GQLDescription("Optional substring match on the title")
    titleContains: Option[String],
    @GQLDescription("Filter by genre")
    genre: Option[Genre],
    @GQLDescription("Only return books published in or after this year")
    minYear: Option[Int]
  )

  given Schema[Any, Author]    = Schema.gen
  given Schema[Any, Book]      = Schema.gen
  given ArgBuilder[BookFilter] = ArgBuilder.gen

  final case class BookArgs(
    @GQLDescription("The book identifier")
    id: String
  )

  final case class SearchArgs(
    @GQLDescription("Optional filter criteria")
    filter: Option[BookFilter],
    @GQLDescription("Maximum number of books to return")
    limit: Option[Int]
  )

  final case class AddBookArgs(
    title: String,
    year: Int,
    rating: Double,
    inStock: Boolean,
    genre: Genre,
    authorName: String
  )

  final case class DefaultArgs(
    @GQLDefault("\"book\"")
    prefix: String = "book",
    @GQLDefault("2")
    count: Int = 2
  )

  final case class LimitArgs(
    limit: Int
  )

  final case class EnumArgs(genre: Genre)
  final case class TagArgs(tags: List[String])
  final case class RecursiveInput(label: String, next: Option[RecursiveInput])
  given Schema[Any, RecursiveInput] = Schema.gen
  given ArgBuilder[RecursiveInput]  = ArgBuilder.gen
  final case class RecursiveInputArgs(node: RecursiveInput)
  final case class RecursiveOnly(self: () => RecursiveOnly)
  given Schema[Any, RecursiveOnly] = Schema.gen
  final case class DeleteBookArgs(id: String)

  enum SearchHit {
    case BookHit(id: String, title: String)
    case AuthorHit(id: String, name: String)
  }

  given Schema[Any, SearchHit] = Schema.gen

  final case class FloatArgs(ratio: Double)
  final case class BoolArgs(flag: Boolean)
  final case class BigDecimalArgs(amount: BigDecimal)
  final case class BigIntArgs(total: BigInt)
  final case class LongArgs(count: Long)
  final case class CustomTag(value: String)
  given Schema[Any, CustomTag] = Schema.stringSchema.contramap(_.value)
  given ArgBuilder[CustomTag]  = ArgBuilder.string.map(CustomTag.apply)
  final case class CustomTagArgs(tag: CustomTag)
  final case class NestedInput(requiredName: String, note: Option[String])
  final case class NestedInputArgs(item: NestedInput)

  @GQLDescription("Root query operations for the library")
  final case class Queries(
    @GQLDescription("Look up a single book by id")
    book: BookArgs => Option[Book],
    @GQLDescription("List all books")
    books: () => List[Book],
    @GQLDescription("Search books using an optional filter")
    searchBooks: SearchArgs => List[Book],
    @GQLDescription("Total number of books in the catalog")
    bookCount: () => Int,
    @GQLDescription("Format a label with default arguments")
    formatLabel: DefaultArgs => String,
    @GQLDescription("Echo a genre enum value")
    echoGenre: EnumArgs => Genre,
    @GQLDescription("Join a list of tag strings")
    joinTags: TagArgs => String,
    @GQLDescription("An expensive query annotated with @cost")
    @GQLCost(10.0, List("limit"))
    expensiveReport: LimitArgs => List[String],
    @GQLDescription("Always fails by throwing an exception")
    throwingField: () => String,
    @GQLDescription("Always fails with a ZIO error")
    failingEffect: () => ZIO[Any, RuntimeException, String],
    @GQLDescription("Search across books and authors (union)")
    searchAny: () => List[SearchHit],
    @GQLDescription("Echo a float value")
    echoFloat: FloatArgs => Double,
    @GQLDescription("Echo a boolean value")
    echoBool: BoolArgs => Boolean,
    @GQLDescription("Accept a required input object field")
    echoNested: NestedInputArgs => String,
    @GQLDescription("Echo a BigDecimal value")
    echoBigDecimal: BigDecimalArgs => BigDecimal,
    @GQLDescription("Echo a BigInt value")
    echoBigInt: BigIntArgs => BigInt,
    @GQLDescription("Echo a Long value")
    echoLong: LongArgs => Long,
    @GQLDescription("Echo a custom string-like scalar")
    echoCustomTag: CustomTagArgs => CustomTag
  )

  @GQLDescription("Root mutation operations for the library")
  final case class Mutations(
    @GQLDescription("Add a new book to the catalog")
    addBook: AddBookArgs => Book,
    @GQLDescription("Remove a book from the catalog by id")
    deleteBook: DeleteBookArgs => Boolean
  )

  final case class Subscriptions(
    bookAdded: ZStream[Any, Nothing, String]
  )

  /** Stateful test fixture with resolver call counters to prove refused queries never execute resolvers. */
  final class LibraryApi(withMutations: Boolean = true, withSubscriptions: Boolean = false) {
    val resolverCalls: AtomicInteger = new AtomicInteger(0)
    val mutationCalls: AtomicInteger = new AtomicInteger(0)

    private val defaultAuthor: Author = Author("a1", "Ada Lovelace", () => storedBooks.filter(_.id == "b1"))
    private val secondAuthor: Author  = Author("a2", "Martin Odersky", () => storedBooks.filter(_.id == "b2"))

    @volatile private var storedBooks: List[Book] = List(
      Book("b1", "Notes on the Analytical Engine", 1843, 4.9, true, Genre.TECHNICAL, () => defaultAuthor),
      Book("b2", "Programming in Scala", 2021, 4.8, true, Genre.TECHNICAL, () => secondAuthor),
      Book("b3", "Dune", 1965, 4.7, false, Genre.SCIFI, () => Author("a3", "Frank Herbert", () => Nil))
    )

    private def recordCall(): Unit = { resolverCalls.incrementAndGet(); () }

    def resetCounters(): Unit = {
      resolverCalls.set(0)
      mutationCalls.set(0)
    }

    private val queries = Queries(
      book = args => {
        recordCall()
        storedBooks.find(_.id == args.id)
      },
      books = () => {
        recordCall()
        storedBooks
      },
      searchBooks = args => {
        recordCall()
        val filtered = args.filter.fold(storedBooks) { f =>
          storedBooks.filter { b =>
            f.titleContains.forall(sub => b.title.toLowerCase.contains(sub.toLowerCase)) &&
            f.genre.forall(_ == b.genre) &&
            f.minYear.forall(y => b.year >= y)
          }
        }
        args.limit.fold(filtered)(n => filtered.take(n))
      },
      bookCount = () => {
        recordCall()
        storedBooks.size
      },
      formatLabel = args => {
        recordCall()
        s"${args.prefix}:${args.count}"
      },
      echoGenre = args => {
        recordCall()
        args.genre
      },
      joinTags = args => {
        recordCall()
        args.tags.mkString(",")
      },
      expensiveReport = args => {
        recordCall()
        List.fill(args.limit)("row")
      },
      throwingField = () => {
        recordCall()
        throw new IllegalStateException("database connection lost")
      },
      failingEffect = () => {
        recordCall()
        ZIO.fail(new RuntimeException("downstream timeout"))
      },
      searchAny = () => {
        recordCall()
        List(SearchHit.BookHit("b1", "Notes on the Analytical Engine"), SearchHit.AuthorHit("a1", "Ada Lovelace"))
      },
      echoFloat = args => {
        recordCall()
        args.ratio
      },
      echoBool = args => {
        recordCall()
        args.flag
      },
      echoNested = args => {
        recordCall()
        args.item.requiredName
      },
      echoBigDecimal = args => {
        recordCall()
        args.amount
      },
      echoBigInt = args => {
        recordCall()
        args.total
      },
      echoLong = args => {
        recordCall()
        args.count
      },
      echoCustomTag = args => {
        recordCall()
        args.tag
      }
    )

    private val mutations = Mutations(
      addBook = args => {
        mutationCalls.incrementAndGet()
        val id     = s"b${storedBooks.size + 1}"
        val author = Author(s"a-${id}", args.authorName, () => storedBooks.filter(_.id == id))
        val book   = Book(id, args.title, args.year, args.rating, args.inStock, args.genre, () => author)
        storedBooks = storedBooks :+ book
        book
      },
      deleteBook = args => {
        mutationCalls.incrementAndGet()
        val before = storedBooks.size
        storedBooks = storedBooks.filterNot(_.id == args.id)
        storedBooks.size < before
      }
    )

    private val subscriptions = Subscriptions(
      bookAdded = ZStream.succeed("b1")
    )

    lazy val api: GraphQL[Any] = (withMutations, withSubscriptions) match {
      case (true, true)   => graphQL(RootResolver(queries, mutations, subscriptions))
      case (true, false)  => graphQL(RootResolver(queries, mutations))
      case (false, true)  => graphQL(RootResolver(queries, (), subscriptions))
      case (false, false) => graphQL(RootResolver(queries))
    }
  }

  /** API with a recursive input object to verify schema derivation refuses cycles cleanly. */
  final case class RecursiveInputQueries(walk: RecursiveInputArgs => String)
  val recursiveInputApi: GraphQL[Any] = graphQL(RootResolver(RecursiveInputQueries(args => args.node.label)))

  /** API returning a type with only recursive object fields (no scalar leaves). */
  final case class RecursiveOnlyQueries(loop: () => RecursiveOnly)
  private lazy val loopNode: RecursiveOnly = RecursiveOnly(() => loopNode)
  val recursiveOnlyApi: GraphQL[Any]       = graphQL(RootResolver(RecursiveOnlyQueries(() => loopNode)))

  /** API with a slow resolver to verify timeouts return a tool error. */
  final case class SlowQueries(slow: () => ZIO[Any, Nothing, String])
  val slowApi: GraphQL[Any] =
    graphQL(RootResolver(SlowQueries(() => ZIO.sleep(zio.Duration.fromMillis(500)).as("done"))))
}
