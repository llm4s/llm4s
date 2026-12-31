package org.llm4s.agent.a2a

import com.sun.net.httpserver.{ HttpExchange, HttpServer }
import org.llm4s.agent.{ Agent, AgentFixture, ScriptedLLMClient, SpecTools }
import org.llm4s.agent.SpecTools.{ call, calling }
import org.llm4s.agent.graph.tool.{ ToolContent, ToolOutcome }
import org.llm4s.error.CancelledError
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model._
import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.types.Result
import org.scalatest.Assertions.fail

import java.net.{ InetAddress, InetSocketAddress }
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.util.concurrent.{ CopyOnWriteArrayList, CountDownLatch, Executors }
import scala.jdk.CollectionConverters._
import scala.util.Using

/** Requests, replies and agents for the adapter's specs. */
private[a2a] object A2aTestSupport:

  val card: A2aAgentCard =
    A2aAgentCard("Helper", "Answers questions", "https://agents.example.com/a2a")
      .withSkills(Vector(A2aSkill("answer", "Answer", "Answers a question", Vector("qa"), Vector("What is A2A?"))))

  def server(agent: Agent, options: A2aOptions = A2aOptions.default): A2aServer =
    A2aServer(agent, card, options).fold(e => fail(e.message), identity)

  def rpc(method: String, params: ujson.Value, id: ujson.Value = ujson.Num(1)): String =
    ujson.write(ujson.Obj("jsonrpc" -> "2.0", "id" -> id, "method" -> method, "params" -> params))

  def userMessage(
    parts: Seq[ujson.Value],
    contextId: Option[String] = None,
    taskId: Option[String] = None
  ): ujson.Obj =
    val m = ujson.Obj("role" -> "ROLE_USER", "messageId" -> java.util.UUID.randomUUID().toString, "parts" -> parts)
    contextId.foreach(c => m("contextId") = c)
    taskId.foreach(t => m("taskId") = t)
    m

  def text(value: String): ujson.Obj = ujson.Obj("text" -> value)

  def answers(entries: (String, ujson.Value)*): ujson.Obj =
    ujson.Obj("data" -> ujson.Obj("answers" -> ujson.Obj.from(entries)))

  def sendParams(message: ujson.Obj): ujson.Obj = ujson.Obj("message" -> message)

  /** The single reply's JSON, failing on a stream. */
  def single(reply: A2aReply): ujson.Value = reply match
    case A2aReply.Single(json) => ujson.read(json)
    case other                 => fail(s"expected a single reply, got $other")

  /** Every response a streamed reply writes. */
  def events(reply: A2aReply): Vector[ujson.Value] = reply match
    case A2aReply.Events(write) =>
      val seen = new CopyOnWriteArrayList[String]()
      write { json =>
        val _ = seen.add(json)
      }
      seen.asScala.toVector.map(ujson.read(_))
    case other => fail(s"expected a stream, got $other")

  extension (server: A2aServer)
    def rpcCall(method: String, params: ujson.Value, scope: A2aScope = A2aScope.Unscoped): ujson.Value =
      single(server.handle(rpc(method, params), scope))
    def send(message: ujson.Obj, scope: A2aScope = A2aScope.Unscoped): ujson.Value =
      rpcCall("SendMessage", sendParams(message), scope)

  /** The `result.task` of a reply, failing on an error. */
  def task(response: ujson.Value): ujson.Value =
    response.obj.get("error").foreach(e => fail(s"expected a result, got error $e"))
    response("result")("task")

  def errorCode(response: ujson.Value): Int =
    response.obj.get("error").map(_("code").num.toInt).getOrElse(fail(s"expected an error, got $response"))

  def state(task: ujson.Value): String = task("status")("state").str

  def answerText(task: ujson.Value): String = task("artifacts")(0)("parts")(0)("text").str

  /** The interrupts listed in an input-required task's status message. */
  def interrupts(task: ujson.Value): Vector[ujson.Value] =
    task("status")("message")("parts").arr
      .collectFirst { case p if p.obj.contains("data") => p("data")("interrupts") }
      .map(_.arr.toVector)
      .getOrElse(fail(s"no interrupts in $task"))

  /** A model that streams `chunks` of its answer, then returns their concatenation. */
  final class StreamingClient(chunks: String*) extends LLMClient:
    private def completion = Completion(
      "c",
      Instant.EPOCH,
      ModelName("test-model"),
      AssistantMessage(Some(chunks.mkString), Nil),
      Some(TokenUsage(promptTokens = 5, completionTokens = 3, totalTokens = 8))
    )
    override def complete(conversation: Conversation, options: CompletionOptions): Result[Completion] =
      Right(completion)
    override def streamComplete(conversation: Conversation, options: CompletionOptions)(
      onChunk: StreamedChunk => Unit
    ): Result[Completion] =
      chunks.foreach(c => onChunk(StreamedChunk("c", Some(c))))
      Right(completion)
    override def contextWindow: Int     = 4096
    override def reserveCompletion: Int = 1024

  /** `agent` served as a transport serves it, on a free port. `methods` are the JSON-RPC methods called so far. */
  final class Served(agent: Agent, streaming: Boolean = true) extends AutoCloseable:
    private val http     = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    val url: String      = s"http://127.0.0.1:${http.getAddress.getPort}"
    val methods          = new CopyOnWriteArrayList[String]()
    val server: A2aServer =
      A2aServer(agent, A2aAgentCard("Helper", "Answers questions", s"$url/a2a")).fold(e => fail(e.message), identity)

    http.setExecutor(executor)
    http.createContext(A2aAgentCard.WellKnownPath, x => answer(x, ujson.write(card)))
    http.createContext("/a2a", x => rpc(x))
    http.start()

    private def card =
      val json = server.card.toJson
      json("capabilities")("streaming") = streaming
      json

    private def rpc(x: HttpExchange): Unit =
      val body = new String(x.getRequestBody.readAllBytes(), UTF_8)
      methods.add(ujson.read(body)("method").str)
      server.handle(body, A2aScope.Unscoped, Option(x.getRequestHeaders.getFirst("A2A-Version"))) match
        case A2aReply.Single(json) => answer(x, json)
        case A2aReply.NoReply      => x.sendResponseHeaders(204, -1)
        case A2aReply.Events(write) =>
          x.getResponseHeaders.set("Content-Type", A2aSse.ContentType)
          x.sendResponseHeaders(200, 0)
          Using.resource(x.getResponseBody) { out =>
            write { json =>
              out.write(A2aSse.frame(json).getBytes(UTF_8))
              out.flush()
            }
          }

    private def answer(x: HttpExchange, json: String): Unit =
      val bytes = json.getBytes(UTF_8)
      x.getResponseHeaders.set("Content-Type", "application/json")
      x.sendResponseHeaders(200, bytes.length)
      Using.resource(x.getResponseBody)(_.write(bytes))

    def close(): Unit =
      http.stop(0)
      executor.shutdownNow(): Unit

  /** An agent whose tool runs until it is cancelled: `entered` when it starts, `stopped` when it is interrupted. */
  final class Slow:
    val entered = new CountDownLatch(1)
    val stopped = new CountDownLatch(1)
    private val tool = SpecTools.tool("slow") { (_, _) =>
      entered.countDown()
      if CancelledError.attempt("slow")(Right(Thread.sleep(60_000))).isLeft then stopped.countDown()
      ToolOutcome.success(ToolContent.Json(ujson.Str("never")))
    }
    val agent: Agent = AgentFixture.built(
      Agent.builder("assistant", ScriptedLLMClient.of(calling(call("c1", "slow")))).withToolSet(SpecTools.set(tool))
    )
