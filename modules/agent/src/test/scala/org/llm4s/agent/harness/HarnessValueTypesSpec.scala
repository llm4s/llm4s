package org.llm4s.agent.harness

import org.llm4s.agent.graph.ReplayGuard
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The small contracts of the harness value types: wire names, JSON, setters and the bounds of [[StoreLimits]] (#2241). */
class HarnessValueTypesSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val todos = Vector(
    Todo("1", "read the report", TodoStatus.Pending),
    Todo("2", "draft a reply", TodoStatus.InProgress),
    Todo("3", "file the ticket", TodoStatus.Done)
  )

  private val path      = VPath("/skills/pdf-tools/SKILL.md").value
  private val otherPath = VPath("/skills/csv-tools/SKILL.md").value

  // every field differs from every other, so a setter that writes the wrong field cannot pass
  private val skill = Skill(
    name = "pdf-tools",
    description = "Extract text from PDFs",
    path = path,
    allowedTools = Vector("read_file", "grep"),
    license = Some("Apache-2.0"),
    metadata = Map("author" -> "docs-team")
  )

  /** The messages of `error` and its causes: upickle reports the path, and the reader's own message as its cause. */
  private def causes(error: Throwable): String =
    Iterator.iterate(error)(_.getCause).takeWhile(_ != null).map(_.getMessage).mkString("; ")

  "TodoStatus.wire" should "be pending, in_progress and done" in {
    TodoStatus.Pending.wire shouldBe "pending"
    TodoStatus.InProgress.wire shouldBe "in_progress"
    TodoStatus.Done.wire shouldBe "done"
  }

  "TodoStatus.fromWire" should "read back the wire name of every status" in {
    TodoStatus.values should have size 3
    TodoStatus.values.foreach(status => TodoStatus.fromWire(status.wire) shouldBe Some(status))
  }

  it should "be None for a name that is not a status" in {
    TodoStatus.fromWire("doing") shouldBe None
    TodoStatus.fromWire("") shouldBe None
  }

  it should "be case-sensitive" in {
    TodoStatus.fromWire("Pending") shouldBe None
    TodoStatus.fromWire("IN_PROGRESS") shouldBe None
    TodoStatus.fromWire("InProgress") shouldBe None
  }

  "A Todo" should "be written with its status's wire name and read back equal" in {
    val json = upickle.default.writeJs(todos(1))

    json shouldBe ujson.Obj("id" -> "2", "content" -> "draft a reply", "status" -> "in_progress")
    upickle.default.read[Todo](json) shouldBe todos(1)
  }

  it should "fail to read with a status that is not a wire name" in {
    val json = """{"id":"1","content":"read the report","status":"doing"}"""

    val error = the[Exception] thrownBy upickle.default.read[Todo](json)

    error.getMessage should include("status")
    causes(error) should include("unknown todo status 'doing'")
  }

  "A TodoList" should "round-trip all three statuses and its nextId through JSON" in {
    val list = TodoList(todos, 4L)

    val json = upickle.default.write(list)

    ujson.read(json)("todos").arr.map(_("status").str).toVector shouldBe Vector("pending", "in_progress", "done")
    ujson.read(json)("nextId").num shouldBe 4
    upickle.default.read[TodoList](json) shouldBe list
  }

  it should "fail to read when one of its todos has an unknown status" in {
    val json = """{"todos":[{"id":"1","content":"a","status":"Pending"}],"nextId":2}"""

    val error = the[Exception] thrownBy upickle.default.read[TodoList](json)

    error.getMessage should include("['todos'][0]['status']")
    causes(error) should include("unknown todo status 'Pending'")
  }

  "Todo.withContent" should "change only the content" in {
    todos.head.withContent("read the appendix") shouldBe Todo("1", "read the appendix", TodoStatus.Pending)
    todos.head.content shouldBe "read the report"
  }

  "Todo.withStatus" should "change only the status" in {
    todos.head.withStatus(TodoStatus.Done) shouldBe Todo("1", "read the report", TodoStatus.Done)
    todos.head.status shouldBe TodoStatus.Pending
  }

  "Todo.withId" should "change only the id" in {
    todos.head.withId("9") shouldBe Todo("9", "read the report", TodoStatus.Pending)
  }

  "TodoList.empty" should "have no todos and take 1 as its next id" in {
    TodoList.empty.todos shouldBe empty
    TodoList.empty.nextId shouldBe 1L
  }

  "TodoList.withTodos" should "change only the todos" in {
    val list = TodoList(todos, 4L)

    val changed = list.withTodos(todos.take(1))

    changed.todos shouldBe todos.take(1)
    changed.nextId shouldBe 4L
    list.todos shouldBe todos
  }

  "TodoList.withNextId" should "change only the next id" in {
    val list = TodoList(todos, 4L)

    val changed = list.withNextId(7L)

    changed.nextId shouldBe 7L
    changed.todos shouldBe todos
    list.nextId shouldBe 4L
  }

  private def fields(s: Skill) = (s.name, s.description, s.path, s.allowedTools, s.license, s.metadata)

  "Skill.apply" should "default to no allowed tools, no license and no metadata" in {
    val minimal = Skill("pdf-tools", "Extract text from PDFs", path)

    fields(minimal) shouldBe (("pdf-tools", "Extract text from PDFs", path, Vector.empty, None, Map.empty))
  }

  "Skill.withName" should "change only the name" in {
    fields(skill.withName("csv-tools")) shouldBe fields(skill).copy(_1 = "csv-tools")
  }

  "Skill.withDescription" should "change only the description" in {
    fields(skill.withDescription("Read CSV files")) shouldBe fields(skill).copy(_2 = "Read CSV files")
  }

  "Skill.withPath" should "change only the path" in {
    fields(skill.withPath(otherPath)) shouldBe fields(skill).copy(_3 = otherPath)
  }

  "Skill.withAllowedTools" should "change only the allowed tools" in {
    fields(skill.withAllowedTools(Vector("ls"))) shouldBe fields(skill).copy(_4 = Vector("ls"))
  }

  "Skill.withLicense" should "change only the license, given an Option" in {
    fields(skill.withLicense(Some("MIT"))) shouldBe fields(skill).copy(_5 = Some("MIT"))
    fields(skill.withLicense(None)) shouldBe fields(skill).copy(_5 = None)
  }

  it should "take a plain string as Some of it" in {
    skill.withLicense("MIT") shouldBe skill.withLicense(Some("MIT"))
    skill.withLicense("MIT").license shouldBe Some("MIT")
  }

  "Skill.withMetadata" should "change only the metadata" in {
    fields(skill.withMetadata(Map("version" -> "2"))) shouldBe fields(skill).copy(_6 = Map("version" -> "2"))
  }

  "A Skill setter" should "leave the skill it was called on unchanged" in {
    skill.withName("csv-tools").withLicense(None).withMetadata(Map.empty)

    fields(skill) shouldBe ((
      "pdf-tools",
      "Extract text from PDFs",
      path,
      Vector("read_file", "grep"),
      Some("Apache-2.0"),
      Map("author" -> "docs-team")
    ))
  }

  private def limits(l: StoreLimits) = (l.maxItemBytes, l.maxItems, l.maxBytes)

  "StoreLimits.default" should "be 64 KiB an item, 1000 items and 4 MiB" in {
    limits(StoreLimits.default) shouldBe ((65536, 1000, 4194304L))
    StoreLimits() shouldBe StoreLimits.default
  }

  "StoreLimits.withMaxItemBytes" should "change only the bound on one item" in {
    limits(StoreLimits.default.withMaxItemBytes(10)) shouldBe ((10, 1000, 4194304L))
  }

  "StoreLimits.withMaxItems" should "change only the number of items" in {
    limits(StoreLimits.default.withMaxItems(5)) shouldBe ((65536, 5, 4194304L))
  }

  "StoreLimits.withMaxBytes" should "change only the total size" in {
    limits(StoreLimits.default.withMaxBytes(1L << 40)) shouldBe ((65536, 1000, 1L << 40))
  }

  // a setter rebuilds through `apply`, so it checks the same bounds
  "A StoreLimits setter" should "refuse an out-of-range value, as apply does" in {
    val noItems = the[IllegalArgumentException] thrownBy StoreLimits.default.withMaxItems(0)
    noItems.getMessage should include("maxItems must be positive, was 0")

    val noBytes = the[IllegalArgumentException] thrownBy StoreLimits.default.withMaxBytes(-1)
    noBytes.getMessage should include("maxBytes must be positive, was -1")

    val noItemBytes = the[IllegalArgumentException] thrownBy StoreLimits.default.withMaxItemBytes(0)
    noItemBytes.getMessage should include("maxItemBytes must be in 1..1048576, was 0")

    (the[IllegalArgumentException] thrownBy StoreLimits(maxItems = 0)).getMessage shouldBe noItems.getMessage
  }

  it should "accept an item bound up to the largest outcome a store holds, and no larger" in {
    val largest = ReplayGuard.DefaultMaxOutcomeBytes

    StoreLimits.default.withMaxItemBytes(largest).maxItemBytes shouldBe largest
    an[IllegalArgumentException] should be thrownBy StoreLimits.default.withMaxItemBytes(largest + 1)
  }

  it should "accept the smallest value of each bound" in {
    limits(StoreLimits.default.withMaxItemBytes(1).withMaxItems(1).withMaxBytes(1L)) shouldBe ((1, 1, 1L))
  }
}
