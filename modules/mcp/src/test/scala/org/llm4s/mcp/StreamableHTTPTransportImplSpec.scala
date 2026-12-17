package org.llm4s.mcp

import ch.qos.logback.classic.{ Level, Logger => LBLogger }
import org.llm4s.http.{ HttpResponse, StubbedHttpCalls }
import org.llm4s.llmconnect.auth.ApiKeyProvider
import org.llm4s.types.ProviderModelTypes.ApiKey
import org.llm4s.types.Result
import org.scalamock.scalatest.MockFactory
import org.scalatest.matchers.should.Matchers
import org.scalatest.Outcome
import org.scalatest.wordspec.AnyWordSpec
import org.slf4j.LoggerFactory
import upickle.default._

import scala.concurrent.duration._

/**
 * Comprehensive unit tests for StreamableHTTPTransportImpl.
 *
 * Tests the MCP 2025-06-18 Streamable HTTP transport protocol implementation including:
 * - Request/response handling
 * - Advanced SSE stream parsing (multi-line data fields)
 * - Session management
 * - Error handling (400, 401, 403, 404, 405, 500, 503)
 * - Notification sending
 */
class StreamableHTTPTransportImplSpec extends AnyWordSpec with Matchers with MockFactory {

  override def withFixture(test: NoArgTest): Outcome = {
    val logger   = LoggerFactory.getLogger("org.llm4s.mcp.StreamableHTTPTransportImpl").asInstanceOf[LBLogger]
    val previous = logger.getLevel
    logger.setLevel(Level.OFF)
    try super.withFixture(test)
    finally logger.setLevel(previous)
  }

  // Test data
  val testUrl     = "http://localhost:8080/mcp"
  val testName    = "test-transport"
  val testTimeout = 5.seconds

  // Helper to create HTTP responses
  def httpResponse(
    statusCode: Int,
    body: String,
    headers: Map[String, Seq[String]] = Map.empty
  ): HttpResponse =
    HttpResponse(statusCode = statusCode, body = body, headers = headers)

  // Helper to create JSON-RPC request
  def createRequest(method: String, id: String): JsonRpcRequest =
    JsonRpcRequest(
      jsonrpc = "2.0",
      method = method,
      id = id,
      params = None
    )

  // Helper to create JSON-RPC response
  def createResponse(id: String, result: Option[ujson.Value] = None): String =
    write(
      JsonRpcResponse(
        jsonrpc = "2.0",
        id = id,
        result = result,
        error = None
      )
    )

  // Helper to create JSON-RPC error response
  def createErrorResponse(id: String, code: Int, message: String): String =
    write(
      JsonRpcResponse(
        jsonrpc = "2.0",
        id = id,
        result = None,
        error = Some(JsonRpcError(code = code, message = message, data = None))
      )
    )

  // Helper to create SSE formatted response
  def createSSEResponse(data: String, eventType: Option[String] = None, id: Option[String] = None): String = {
    val lines = scala.collection.mutable.ListBuffer[String]()
    eventType.foreach(e => lines += s"event: $e")
    id.foreach(i => lines += s"id: $i")
    lines += s"data: $data"
    lines += "" // Empty line terminates event
    lines.mkString("\n")
  }

  "StreamableHTTPTransportImpl initialization" should {

    "create transport with correct configuration" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      transport.name shouldBe testName
    }
  }

  "StreamableHTTPTransportImpl.sendRequest" should {

    "send POST request with correct base headers for initialize" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request      = createRequest("initialize", "1")
      val responseJson = createResponse("1", Some(ujson.Obj("protocolVersion" -> "2025-06-18")))

      (mockHttp.onPost _)
        .when(
          testUrl,
          Map(
            "Content-Type" -> "application/json",
            "Accept"       -> "application/json, text/event-stream"
          ),
          *,
          testTimeout
        )
        .returns(Right(httpResponse(200, responseJson)))

      val result = transport.sendRequest(request)
      result.isRight shouldBe true
    }

    "NOT include MCP-Protocol-Version header on initialize request" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request      = createRequest("initialize", "1")
      val responseJson = createResponse("1")

      // Stub to capture headers
      var capturedHeaders: Map[String, String] = Map.empty
      (mockHttp.onPost _)
        .when(*, *, *, *)
        .onCall { (_: String, headers: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
          Right {
            capturedHeaders = headers
            httpResponse(200, responseJson)
          }
        }

      transport.sendRequest(request)

      // Verify no protocol version header on initialize
      capturedHeaders should not contain key("MCP-Protocol-Version")
    }

    "include MCP-Protocol-Version header on non-initialize requests" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      // Capture headers from both calls
      var callCount                              = 0
      var secondCallHeaders: Map[String, String] = Map.empty
      val initRequest                            = createRequest("initialize", "1")
      val initResponseJson                       = createResponse("1")
      val request                                = createRequest("tools/list", "2")
      val responseJson                           = createResponse("2")

      (mockHttp.onPost _)
        .when(*, *, *, *)
        .onCall { (_: String, headers: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
          Right {
            callCount += 1
            if (callCount == 1) {
              // First call: initialize
              httpResponse(200, initResponseJson)
            } else {
              // Second call: capture headers
              secondCallHeaders = headers
              httpResponse(200, responseJson)
            }
          }
        }

      // First initialize
      transport.sendRequest(initRequest)

      // The client records the version the handshake agreed (#3079): an older one than the client offered
      transport.useProtocolVersion("2025-03-26")
      val result = transport.sendRequest(request)
      result.isRight shouldBe true

      // Verify the agreed protocol version is in the second call
      (secondCallHeaders should contain).key("MCP-Protocol-Version")
      secondCallHeaders("MCP-Protocol-Version") shouldBe "2025-03-26"
    }

    "handle successful JSON response" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request      = createRequest("initialize", "1")
      val responseJson = createResponse("1", Some(ujson.Obj("serverInfo" -> ujson.Obj("name" -> "test"))))

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, responseJson)))

      val result = transport.sendRequest(request)
      result.isRight shouldBe true
      result.map(_.id) shouldBe Right("1")
    }

    "handle successful SSE stream response" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request        = createRequest("initialize", "1")
      val responseJson   = createResponse("1", Some(ujson.Obj("serverInfo" -> ujson.Obj("name" -> "test"))))
      val sseResponse    = createSSEResponse(responseJson)
      val contentTypeSSE = Map("content-type" -> Seq("text/event-stream; charset=utf-8"))

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, sseResponse, contentTypeSSE)))

      val result = transport.sendRequest(request)
      result.isRight shouldBe true
      result.map(_.id) shouldBe Right("1")
    }

    "extract session ID from initialize response headers" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request       = createRequest("initialize", "1")
      val responseJson  = createResponse("1")
      val request2      = createRequest("tools/list", "2")
      val responseJson2 = createResponse("2")

      // Capture headers from both calls
      var callCount                              = 0
      var secondCallHeaders: Map[String, String] = Map.empty

      (mockHttp.onPost _)
        .when(*, *, *, *)
        .onCall { (_: String, headers: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
          Right {
            callCount += 1
            if (callCount == 1) {
              // First call: initialize with session
              httpResponse(200, responseJson, Map("mcp-session-id" -> Seq("session-123")))
            } else {
              // Second call: capture headers
              secondCallHeaders = headers
              httpResponse(200, responseJson2)
            }
          }
        }

      transport.sendRequest(request)

      val result = transport.sendRequest(request2)
      result.isRight shouldBe true

      // Verify session header is present in second request
      (secondCallHeaders should contain).key("mcp-session-id")
      secondCallHeaders("mcp-session-id") shouldBe "session-123"
    }

    "handle server without session management" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request      = createRequest("initialize", "1")
      val responseJson = createResponse("1")
      val headers      = Map.empty[String, Seq[String]] // No session header

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, responseJson, headers)))

      val result = transport.sendRequest(request)
      result.isRight shouldBe true

      // Next request should not include session header
      var capturedHeaders: Map[String, String] = Map.empty
      val request2                             = createRequest("tools/list", "2")
      val responseJson2                        = createResponse("2")

      (mockHttp.onPost _)
        .when(*, *, *, *)
        .onCall { (_: String, headers: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
          Right {
            capturedHeaders = headers
            httpResponse(200, responseJson2)
          }
        }

      transport.sendRequest(request2)

      // Verify no session header
      capturedHeaders should not contain key("mcp-session-id")
    }
  }

  "StreamableHTTPTransportImpl error handling" should {

    "handle HTTP 400 Bad Request error" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request = createRequest("initialize", "1")
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(400, "Bad Request: Invalid parameters")))

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map { error =>
        error.message should include("HTTP error 400")
        error.message should include("Bad Request")
      }
    }

    "handle HTTP 401 Unauthorized error" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request = createRequest("initialize", "1")
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(401, "Unauthorized")))

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map(error => error.message should include("HTTP error 401"))
    }

    "handle HTTP 403 Forbidden error" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request = createRequest("initialize", "1")
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(403, "Forbidden")))

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map(error => error.message should include("HTTP error 403"))
    }

    "handle HTTP 404 with active session as session expiration" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val initRequest      = createRequest("initialize", "1")
      val initResponseJson = createResponse("1")
      val request          = createRequest("tools/list", "2")

      // Handle both calls
      var callCount = 0
      (mockHttp.onPost _)
        .when(*, *, *, *)
        .onCall { (_: String, _: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
          Right {
            callCount += 1
            if (callCount == 1) {
              // First call: initialize with session
              httpResponse(200, initResponseJson, Map("mcp-session-id" -> Seq("session-123")))
            } else {
              // Second call: 404
              httpResponse(404, "Not Found")
            }
          }
        }

      transport.sendRequest(initRequest)

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map(_.message should include("session expired"))
    }

    "handle HTTP 405 Method Not Allowed error" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request = createRequest("initialize", "1")
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(405, "Method Not Allowed")))

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map { error =>
        error.message should include("Server does not support Streamable HTTP transport")
        error.message should include("405")
      }
    }

    "handle HTTP 500 Internal Server Error" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request = createRequest("initialize", "1")
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(500, "Internal Server Error: Database down")))

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map { error =>
        error.message should include("HTTP error 500")
        error.message should include("Internal Server Error")
      }
    }

    "handle HTTP 503 Service Unavailable error" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request = createRequest("initialize", "1")
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(503, "Service Unavailable")))

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map(error => error.message should include("HTTP error 503"))
    }

    "handle JSON-RPC error responses" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request       = createRequest("initialize", "1")
      val errorResponse = createErrorResponse("1", -32600, "Invalid Request")

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, errorResponse)))

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map(_.message should include("-32600"))
      result.left.map(_.message should include("Invalid Request"))
    }

    "handle malformed JSON in response" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request = createRequest("initialize", "1")
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, "{invalid-json")))

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map(_.message should include("Transport error"))
    }

    "handle network exceptions" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request = createRequest("initialize", "1")
      (mockHttp.onPost _)
        .when(*, *, *, *)
        .returns(Left(org.llm4s.error.TimeoutError("Connection timed out", testTimeout, "http.POST")))

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map(_.message should include("Transport error"))
    }

    "handle connection failures" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request = createRequest("initialize", "1")
      (mockHttp.onPost _)
        .when(*, *, *, *)
        .returns(Left(org.llm4s.error.NetworkError("Connection refused", None, testUrl)))

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map(_.message should include("Transport error"))
    }
  }

  "StreamableHTTPTransportImpl advanced SSE parsing" should {

    "handle SSE with multiple data lines (concatenation with newlines)" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request = createRequest("initialize", "1")

      // Multi-line data field - should be concatenated with newlines
      val sseResponse = Seq(
        "data: {\"jsonrpc\": \"2.0\",",
        "data: \"id\": \"1\",",
        "data: \"result\": {}}",
        ""
      ).mkString("\n")

      val contentType = Map("content-type" -> Seq("text/event-stream"))

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, sseResponse, contentType)))

      val result = transport.sendRequest(request)
      result.isRight shouldBe true
    }

    "handle SSE comments (lines starting with colon)" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request      = createRequest("initialize", "1")
      val responseJson = createResponse("1")

      val sseResponse = Seq(
        ": This is a comment",
        ": Another comment",
        s"data: $responseJson",
        ""
      ).mkString("\n")

      val contentType = Map("content-type" -> Seq("text/event-stream"))

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, sseResponse, contentType)))

      val result = transport.sendRequest(request)
      result.isRight shouldBe true
    }

    "handle SSE retry directives (ignored)" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request      = createRequest("initialize", "1")
      val responseJson = createResponse("1")

      val sseResponse = Seq(
        "retry: 5000",
        s"data: $responseJson",
        ""
      ).mkString("\n")

      val contentType = Map("content-type" -> Seq("text/event-stream"))

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, sseResponse, contentType)))

      val result = transport.sendRequest(request)
      result.isRight shouldBe true
    }

    "handle SSE event type field" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request      = createRequest("initialize", "1")
      val responseJson = createResponse("1")

      val sseResponse = Seq(
        "event: message",
        s"data: $responseJson",
        ""
      ).mkString("\n")

      val contentType = Map("content-type" -> Seq("text/event-stream"))

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, sseResponse, contentType)))

      val result = transport.sendRequest(request)
      result.isRight shouldBe true
    }

    "handle SSE id field" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request      = createRequest("initialize", "1")
      val responseJson = createResponse("1")

      val sseResponse = Seq(
        "id: event-123",
        s"data: $responseJson",
        ""
      ).mkString("\n")

      val contentType = Map("content-type" -> Seq("text/event-stream"))

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, sseResponse, contentType)))

      val result = transport.sendRequest(request)
      result.isRight shouldBe true
    }

    "handle [DONE] sentinel in SSE data" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request      = createRequest("initialize", "1")
      val responseJson = createResponse("1")

      val sseResponse = Seq(
        s"data: $responseJson",
        "",
        "data: [DONE]",
        ""
      ).mkString("\n")

      val contentType = Map("content-type" -> Seq("text/event-stream"))

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, sseResponse, contentType)))

      val result = transport.sendRequest(request)
      result.isRight shouldBe true
    }

    "skip non-JSON-RPC data in SSE stream" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request      = createRequest("initialize", "1")
      val responseJson = createResponse("1")

      val sseResponse = Seq(
        "data: Plain text message",
        "",
        "data: {\"not\": \"json-rpc\"}",
        "",
        s"data: $responseJson",
        ""
      ).mkString("\n")

      val contentType = Map("content-type" -> Seq("text/event-stream"))

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, sseResponse, contentType)))

      val result = transport.sendRequest(request)
      result.isRight shouldBe true
      result.map(_.id) shouldBe Right("1")
    }

    "handle empty SSE stream with no valid JSON-RPC response" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val request = createRequest("initialize", "1")

      // SSE stream with only comments and no JSON-RPC data
      val sseResponse = Seq(
        ": This is a comment",
        "event: info",
        "data: Server ready",
        ""
      ).mkString("\n")

      val contentType = Map("content-type" -> Seq("text/event-stream"))

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, sseResponse, contentType)))

      val result = transport.sendRequest(request)
      result.isLeft shouldBe true
      result.left.map(_.message should include("No valid JSON-RPC response"))
    }
  }

  "StreamableHTTPTransportImpl.sendNotification" should {

    "send notification with Content-Type header" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      var capturedHeaders: Map[String, String] = Map.empty
      val notification = JsonRpcNotification(
        jsonrpc = "2.0",
        method = "notifications/initialized",
        params = None
      )

      (mockHttp.onPost _)
        .when(*, *, *, *)
        .onCall { (_: String, headers: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
          Right {
            capturedHeaders = headers
            httpResponse(200, "")
          }
        }

      val result = transport.sendNotification(notification)
      result.isRight shouldBe true

      // Verify Content-Type header
      (capturedHeaders should contain).key("Content-Type")
      capturedHeaders("Content-Type") shouldBe "application/json"
    }

    "accept both JSON and an event stream on a notification, as the transport requires of every POST" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      var capturedHeaders: Map[String, String] = Map.empty
      (mockHttp.onPost _)
        .when(*, *, *, *)
        .onCall { (_: String, headers: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
          Right {
            capturedHeaders = headers
            httpResponse(202, "")
          }
        }

      transport.sendNotification(JsonRpcNotification("2.0", "notifications/initialized")) shouldBe Right(())
      capturedHeaders.get("Accept") shouldBe Some("application/json, text/event-stream")
    }

    "include MCP-Protocol-Version in notification headers" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      var capturedHeaders: Map[String, String] = Map.empty
      val notification = JsonRpcNotification(
        jsonrpc = "2.0",
        method = "notifications/initialized",
        params = None
      )

      (mockHttp.onPost _)
        .when(*, *, *, *)
        .onCall { (_: String, headers: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
          Right {
            capturedHeaders = headers
            httpResponse(200, "")
          }
        }

      transport.useProtocolVersion("2025-06-18")
      val result = transport.sendNotification(notification)
      result.isRight shouldBe true

      // Verify protocol version header
      (capturedHeaders should contain).key("MCP-Protocol-Version")
      capturedHeaders("MCP-Protocol-Version") shouldBe "2025-06-18"
    }

    "include session ID in notification if present" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val initRequest      = createRequest("initialize", "1")
      val initResponseJson = createResponse("1")
      val notification = JsonRpcNotification(
        jsonrpc = "2.0",
        method = "notifications/initialized",
        params = None
      )

      // Handle both request and notification calls
      var callCount                                = 0
      var notificationHeaders: Map[String, String] = Map.empty
      (mockHttp.onPost _)
        .when(*, *, *, *)
        .onCall { (_: String, headers: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
          Right {
            callCount += 1
            if (callCount == 1) {
              // First call: initialize with session
              httpResponse(200, initResponseJson, Map("mcp-session-id" -> Seq("session-123")))
            } else {
              // Second call: notification - capture headers
              notificationHeaders = headers
              httpResponse(200, "")
            }
          }
        }

      transport.sendRequest(initRequest)

      val result = transport.sendNotification(notification)
      result.isRight shouldBe true

      // Verify session header in notification
      (notificationHeaders should contain).key("mcp-session-id")
      notificationHeaders("mcp-session-id") shouldBe "session-123"
    }

    "handle notification errors" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val notification = JsonRpcNotification(
        jsonrpc = "2.0",
        method = "notifications/initialized",
        params = None
      )

      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(500, "Server Error")))

      val result = transport.sendNotification(notification)
      result.isLeft shouldBe true
      result.left.map(_.message should include("500"))
    }
  }

  "StreamableHTTPTransportImpl.close" should {

    "send DELETE request if session exists" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      // Initialize with session
      val initRequest      = createRequest("initialize", "1")
      val initResponseJson = createResponse("1")
      val headers          = Map("mcp-session-id" -> Seq("session-123"))
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, initResponseJson, headers)))
      transport.sendRequest(initRequest)

      // Expect DELETE on close - capture headers
      var capturedHeaders: Map[String, String] = Map.empty
      (mockHttp.onDelete _)
        .when(*, *, *)
        .onCall { (_: String, headers: Map[String, String], _: scala.concurrent.duration.FiniteDuration) =>
          Right {
            capturedHeaders = headers
            httpResponse(200, "")
          }
        }

      transport.close()

      // Verify session header in DELETE request
      (capturedHeaders should contain).key("mcp-session-id")
      capturedHeaders("mcp-session-id") shouldBe "session-123"
    }

    "clear session after close" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      // Initialize with session
      val initRequest      = createRequest("initialize", "1")
      val initResponseJson = createResponse("1")
      val headers          = Map("mcp-session-id" -> Seq("session-123"))
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, initResponseJson, headers)))
      transport.sendRequest(initRequest)

      (mockHttp.onDelete _).when(*, *, *).returns(Right(httpResponse(200, "")))

      transport.close()

      // After close, new requests should not include session
      var capturedHeaders: Map[String, String] = Map.empty
      val request2                             = createRequest("initialize", "2")
      val responseJson2                        = createResponse("2")

      (mockHttp.onPost _)
        .when(*, *, *, *)
        .onCall { (_: String, headers: Map[String, String], _: String, _: scala.concurrent.duration.FiniteDuration) =>
          Right {
            capturedHeaders = headers
            httpResponse(200, responseJson2)
          }
        }

      transport.sendRequest(request2)

      // Verify no session header after close
      capturedHeaders should not contain key("mcp-session-id")
    }

    "handle 405 error during session termination gracefully" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      // Initialize with session
      val initRequest      = createRequest("initialize", "1")
      val initResponseJson = createResponse("1")
      val headers          = Map("mcp-session-id" -> Seq("session-123"))
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, initResponseJson, headers)))
      transport.sendRequest(initRequest)

      // DELETE fails with 405
      (mockHttp.onDelete _).when(*, *, *).returns(Left(org.llm4s.error.NetworkError("connection reset", None, testUrl)))

      // Should not throw
      noException should be thrownBy transport.close()
    }

    "not throw, and still clear the session, when the API key provider throws (#4099)" in {
      val mockHttp           = stub[StubbedHttpCalls]
      @volatile var throwing = false
      val provider = new ApiKeyProvider {
        override def current(): Result[ApiKey] =
          if (throwing) throw new RuntimeException("vault unavailable") else Right(ApiKey("k-4099"))
      }
      val transport = new StreamableHTTPTransportImpl(
        testUrl,
        testName,
        testTimeout,
        MCPHttpOptions().withApiKey(provider).withHttpClient(WholeBodyReplies(mockHttp))
      )

      // Initialize with session
      val headers = Map("mcp-session-id" -> Seq("session-123"))
      (mockHttp.onPost _).when(*, *, *, *).returns(Right(httpResponse(200, createResponse("1"), headers)))
      transport.sendRequest(createRequest("initialize", "1"))

      // The provider throws when close() builds the headers for the DELETE
      throwing = true
      noException should be thrownBy transport.close()

      // The session was cleared, so a second close sends no DELETE
      noException should be thrownBy transport.close()
      (mockHttp.onDelete _).verify(*, *, *).never()
    }

    "allow close without session" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      // Should not throw
      noException should be thrownBy transport.close()
    }
  }

  "StreamableHTTPTransportImpl.generateId" should {

    "generate unique sequential IDs" in {
      val mockHttp  = stub[StubbedHttpCalls]
      val transport = new StreamableHTTPTransportImpl(testUrl, testName, testTimeout, WholeBodyReplies(mockHttp))

      val id1 = transport.generateId()
      val id2 = transport.generateId()
      val id3 = transport.generateId()

      id1 shouldBe "1"
      id2 shouldBe "2"
      id3 shouldBe "3"
    }
  }
}
