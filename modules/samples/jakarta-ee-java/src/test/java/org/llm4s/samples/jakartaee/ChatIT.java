package org.llm4s.samples.jakartaee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The application deployed on Open Liberty (started by the build before this runs), with its client calling a stub
 * Ollama server on {@code stub.port}, which the server's JVM options set as {@code llm4s.base-url}. It runs the real
 * client over HTTP inside the application server: no model and no key. A question containing {@code please fail}
 * gets an HTTP 500 from the stub.
 */
class ChatIT {

    private static final String REPLY = "Hello from the stub";
    private static final List<String> REQUESTS = new CopyOnWriteArrayList<>();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String APP = "http://localhost:" + System.getProperty("http.port", "9080");

    private static HttpServer stub;

    @BeforeAll
    static void startStub() throws IOException {
        int port = Integer.parseInt(System.getProperty("stub.port", "18434"));
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        stub.createContext("/api/chat", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            REQUESTS.add(body);
            boolean fail = body.contains("please fail");
            byte[] answer = (fail
                ? "{\"error\":\"the stub was asked to fail\"}"
                : "{\"model\":\"stub-model\",\"message\":{\"role\":\"assistant\",\"content\":\"" + REPLY + "\"},"
                    + "\"done\":true,\"prompt_eval_count\":12,\"eval_count\":5}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(fail ? 500 : 200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        stub.start();
    }

    @AfterAll
    static void stopStub() {
        stub.stop(0);
    }

    private static HttpResponse<String> post(String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(APP + path))
            .header("Content-Type", "text/plain")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void answersThroughTheConfiguredProvider() throws Exception {
        HttpResponse<String> res = post("/api/chat", "What is Jakarta EE?");
        assertEquals(200, res.statusCode(), res.body());
        assertEquals(REPLY, res.body());
        assertTrue(REQUESTS.stream().anyMatch(r -> r.contains("What is Jakarta EE?") && r.contains("stub-model")),
            REQUESTS.toString());
    }

    @Test
    void reportsAProviderFailureAsABadGateway() throws Exception {
        HttpResponse<String> res = post("/api/chat", "please fail");
        assertEquals(502, res.statusCode(), res.body());
    }

    @Test
    void streamsTheReplyAsServerSentEvents() throws Exception {
        HttpResponse<String> res = post("/api/chat/stream", "Stream it");
        assertEquals(200, res.statusCode(), res.body());
        assertTrue(res.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"),
            res.headers().toString());
        assertTrue(res.body().contains("data: " + REPLY) || res.body().contains("data:" + REPLY), res.body());
    }

    @Test
    void endsAFailedStreamWithAnErrorEvent() throws Exception {
        HttpResponse<String> res = post("/api/chat/stream", "please fail");
        assertEquals(200, res.statusCode(), res.body());
        assertTrue(res.body().contains("event: error") || res.body().contains("event:error"), res.body());
    }

    @Test
    void rejectsAnEmptyQuestion() throws Exception {
        assertEquals(400, post("/api/chat", " ").statusCode());
        assertEquals(400, post("/api/chat/stream", " ").statusCode());
    }

    @Test
    void reportsTheClientInTheReadinessCheck() throws Exception {
        HttpResponse<String> res = HTTP.send(
            HttpRequest.newBuilder(URI.create(APP + "/health/ready")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, res.statusCode(), res.body());
        assertTrue(res.body().contains("\"llm4s\""), res.body());
        assertTrue(res.body().contains("stub-model"), res.body());
    }
}
