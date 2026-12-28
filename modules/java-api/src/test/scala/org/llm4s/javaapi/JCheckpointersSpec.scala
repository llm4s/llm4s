package org.llm4s.javaapi

import org.llm4s.agent.graph.{ GraphError, InMemoryCheckpointer }
import org.llm4s.agent.graph.spi.{ CheckpointStore, CheckpointerBackend, CheckpointerBackends, CheckpointerSettings }
import org.llm4s.error.{ ConfigurationError, NetworkError, ProcessingError, ValidationError }
import org.llm4s.javaapi.usage.ConversationRestartCheck
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.testutil.TestTimeLimit
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URLClassLoader
import java.nio.file.{ Files, Path }
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** #4499: an agent's conversations kept in a store, and continued by their ids. */
class JCheckpointersSpec extends AnyFlatSpec with TestTimeLimit with Matchers {

  /** A model that gives `replies` in order, the last one again and again, and records what each call was sent. */
  final private class Scripted(replies: Result[String]*) extends LLMClient {
    val sent = new CopyOnWriteArrayList[Seq[String]]()
    override def complete(c: Conversation, o: CompletionOptions): Result[Completion] = {
      sent.add(c.messages.map(_.content).toSeq)
      replies(math.min(sent.size, replies.size) - 1)
        .map(text => Completion("id", Instant.EPOCH, ModelName("m"), AssistantMessage(text)))
    }
    override def streamComplete(c: Conversation, o: CompletionOptions)(f: StreamedChunk => Unit): Result[Completion] =
      complete(c, o)
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 512
  }

  private def newFile(): Path = Files.createTempDirectory("java-checkpointers").resolve("chats.db")

  private def agentOver(store: JCheckpointStore, model: LLMClient): JAgent =
    Llm4s.agentBuilder("support", Llm4s.wrapClient(model)).checkpointer(store.checkpointer()).build().get()

  "an agent over JCheckpointers.sqlite" should "continue a conversation by its id after a restart" in {
    val file  = newFile()
    val first = new Scripted(Right("Hello Ada"))
    ConversationRestartCheck.oneProcess(file, Llm4s.wrapClient(first), "customer-42", "My name is Ada").asScala.toList
    ConversationRestartCheck.oneProcess(file, Llm4s.wrapClient(first), "customer-7", "My name is Alan").asScala.toList

    val second = new Scripted(Right("Ada"))
    ConversationRestartCheck
      .oneProcess(file, Llm4s.wrapClient(second), "customer-42", "What is my name?")
      .asScala
      .toList shouldBe List("My name is Ada", "Hello Ada", "What is my name?", "Ada")
    // the model of the new process is sent this conversation, and nothing of the other customer's
    second.sent.asScala.toList shouldBe List(Seq("My name is Ada", "Hello Ada", "What is my name?"))
  }

  it should "drop a conversation with forget(id), so the id starts a new one" in {
    val file  = newFile()
    val model = Llm4s.wrapClient(new Scripted(Right("ok")))
    ConversationRestartCheck.oneProcess(file, model, "c", "one"): Unit
    Using.resource(JCheckpointers.sqlite(file).get())(s =>
      agentOver(s, new Scripted(Right("ok"))).forget("c").isSuccess shouldBe true
    )
    ConversationRestartCheck.oneProcess(file, model, "c", "two").asScala.toList shouldBe List("two", "ok")
  }

  it should "refuse a new turn on a conversation whose last turn failed, until recover finishes it" in {
    val file = newFile()
    val down = NetworkError("down", None, "http://x")
    Using.resource(JCheckpointers.sqlite(file).get()) { store =>
      agentOver(store, new Scripted(Left(down))).run("c", "hello").getError().error should matchPattern {
        case GraphError.NodeFailed(_, _, `down`) =>
      }
    }
    Using.resource(JCheckpointers.sqlite(file).get()) { store =>
      val agent = agentOver(store, new Scripted(Right("hi")))
      agent.run("c", "again").getError().error shouldBe a[GraphError.IncompleteRun]
      agent.recover("c").get().answer().orElseThrow() shouldBe "hi"
      agent.run("c", "again").get().messages().asScala.map(_.content) shouldBe Seq("hello", "hi", "again", "hi")
    }
  }

  "a closed store" should "fail a turn, and take a second close" in {
    val store = JCheckpointers.sqlite(newFile()).get()
    val model = new Scripted(Right("ok"))
    val agent = agentOver(store, model)
    store.close()
    store.close()
    agent.run("c", "hello").isFailure shouldBe true
    model.sent.size shouldBe 0
  }

  "JCheckpointers" should "refuse a null or blank argument, naming it" in {
    def refused(result: LlmResult[JCheckpointStore]) = result.getError().error
    val url                                          = "jdbc:postgresql://localhost/app"
    refused(JCheckpointers.sqlite(null)) shouldBe ValidationError.required("file")
    refused(JCheckpointers.sqlite(Path.of(""))) shouldBe ValidationError.required("file")
    refused(JCheckpointers.postgres(null, "u", "p")) shouldBe ValidationError.required("jdbcUrl")
    refused(JCheckpointers.postgres(" ", "u", "p")) shouldBe ValidationError.required("jdbcUrl")
    refused(JCheckpointers.postgres(url, null, "p")) shouldBe ValidationError.required("user")
    refused(JCheckpointers.postgres(url, "u", null)) shouldBe ValidationError.required("password")
    refused(JCheckpointers.postgres(url, "u", "p", null)) shouldBe ValidationError.required("schema")
    refused(JCheckpointers.postgres(url, "u", "p", " ")) shouldBe ValidationError.required("schema")
  }

  it should "report a file it cannot open as a failed result" in {
    val file = newFile()
    JCheckpointers.sqlite(file.resolveSibling("missing").resolve("chats.db")).isFailure shouldBe true
    Files.writeString(file, "this is a text file, not a database\n" * 100)
    JCheckpointers.sqlite(file).isFailure shouldBe true
  }

  it should "name the dependency to add when the store's module is not on the classpath" in {
    CheckpointerBuilds.open("postgres", Right(Map.empty), CheckpointerBackends.empty).getError().error shouldBe
      ConfigurationError(
        "JCheckpointers.postgres needs llm4s-agent-checkpoint-postgres, which is not on the classpath: add the " +
          "dependency org.llm4s:llm4s-agent-checkpoint-postgres_3 at the same version as llm4s-java-api"
      )
  }

  it should "say so when the store's module is there but cannot be loaded" in {
    val jar      = Files.createTempDirectory("broken-store")
    val services = Files.createDirectories(jar.resolve("META-INF").resolve("services"))
    Files.writeString(services.resolve(classOf[CheckpointerBackend].getName), "org.example.MissingBackend")
    val backends =
      Using.resource(new URLClassLoader(Array(jar.toUri.toURL), null))(loader => CheckpointerBackends.discover(loader))
    val message = CheckpointerBuilds.open("postgres", Right(Map.empty), backends).getError().getMessage
    message should include("needs llm4s-agent-checkpoint-postgres")
    message should include("Provider org.example.MissingBackend not found")
  }

  /** A `postgres` store that keeps what it was opened with, and opens nothing. */
  final private class Recorder(answer: => Result[CheckpointStore]) extends CheckpointerBackend {
    val opened                                                        = new CopyOnWriteArrayList[Map[String, String]]()
    val kind: String                                                  = "postgres"
    def open(settings: CheckpointerSettings): Result[CheckpointStore] = { opened.add(settings.extras); answer }
  }

  "JCheckpointers.postgres" should "check the URL and the schema's name before it connects" in {
    // the real module, no server: both are refused by the store's own checks
    JCheckpointers.postgres("jdbc:mysql://db/app", "ada", "s3cret-word").getError().getMessage should include(
      "jdbc:postgresql://"
    )
    JCheckpointers
      .postgres("jdbc:postgresql://localhost/app", "ada", "s3cret-word", "not a schema")
      .getError()
      .getMessage should include("was 'not a schema'")
  }

  it should "keep the password out of the error when the store fails to open with it" in {
    val failing = new Recorder(Left(ProcessingError("open", "login failed for u/s3cret-word")))
    val values  = Map("url" -> "jdbc:postgresql://localhost/app", "user" -> "u", "password" -> "s3cret-word")
    val error   = CheckpointerBuilds.open("postgres", Right(values), CheckpointerBackends.of(failing)).getError()
    failing.opened.asScala.toList shouldBe List(values)
    error.getMessage should include("login failed for u/")
    (error.toString should not).include("s3cret-word")
  }

  "a JCheckpointStore" should "print its kind only" in {
    val memory =
      new Recorder(Right(CheckpointStore.unmanaged("postgres", new InMemoryCheckpointer())))
    CheckpointerBuilds
      .open("postgres", Right(Map("password" -> "s3cret-word")), CheckpointerBackends.of(memory))
      .get()
      .toString shouldBe "JCheckpointStore(postgres)"
  }

  "JAgent.run(threadId, query)" should "start a conversation, then continue it, blocking or async" in {
    val model = new Scripted(Right("ok"))
    val agent = Llm4s.createAgent(Llm4s.wrapClient(model))
    val first = agent.run("chat-1", "one").get()
    first.threadId() shouldBe "chat-1"
    val second = agent.runAsync("chat-1", "two").get()
    second.messages().asScala.map(_.content) shouldBe Seq("one", "ok", "two", "ok")
    agent.run("chat-2", "three").get().messages().asScala.map(_.content) shouldBe Seq("three", "ok")
  }

  it should "refuse a null argument with nothing run" in {
    val model = new Scripted(Right("ok"))
    val agent = Llm4s.createAgent(Llm4s.wrapClient(model))
    agent.run(null: String, "q").getError().error shouldBe ValidationError.required("threadId")
    agent.run("t", null: String).getError().error shouldBe ValidationError.required("query")
    model.sent.size shouldBe 0
  }
}
