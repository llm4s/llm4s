package org.llm4s.samples.jakartaee;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.llm4s.javaapi.CompletionStream;
import org.llm4s.javaapi.ConversationBuilder;
import org.llm4s.javaapi.JCompletion;
import org.llm4s.javaapi.JLlmClient;
import org.llm4s.javaapi.LlmException;
import org.llm4s.javaapi.LlmResult;

/**
 * {@code POST /api/chat} answers a plain-text question with the model's reply; {@code POST /api/chat/stream} streams
 * it as server-sent events.
 */
@Path("/chat")
@RequestScoped
public class ChatResource {

    private final JLlmClient client;

    @Inject
    public ChatResource(JLlmClient client) {
        this.client = client;
    }

    // For the proxy CDI makes of a @RequestScoped bean; never called by the application.
    protected ChatResource() {
        this(null);
    }

    // The request's thread blocks while the model answers; Open Liberty's thread pool grows to cover it.
    @POST
    @Consumes(MediaType.TEXT_PLAIN)
    @Produces(MediaType.TEXT_PLAIN)
    public Response chat(String question) {
        Reply reply = answer(question);
        return Response.status(reply.status()).entity(reply.body()).build();
    }

    /** An HTTP status and the text to send with it. */
    record Reply(int status, String body) {
    }

    /** The reply to {@code question}: the model's answer, or the status and message of what went wrong. */
    Reply answer(String question) {
        if (question == null || question.isBlank()) {
            return new Reply(400, "Send a question as the request body");
        }
        LlmResult<String> answer = client.complete(conversation(question).build());
        if (answer.isSuccess()) {
            return new Reply(200, answer.get());
        }
        LlmException error = answer.getError();
        return new Reply(statusOf(error), error.getKind() + ": " + error.getMessage());
    }

    // Each piece of the reply is one event, sent from the stream's own thread. Each send waits for its write, so the
    // events stay in order and a client that has gone makes the listener throw, which stops the call. The request's
    // thread waits for the whole reply, then closes the stream and the sink, which ends the response.
    @POST
    @Path("/stream")
    @Consumes(MediaType.TEXT_PLAIN)
    @Produces(MediaType.SERVER_SENT_EVENTS)
    public void stream(String question, @Context SseEventSink sink, @Context Sse sse) {
        if (question == null || question.isBlank()) {
            throw new BadRequestException("Send a question as the request body");
        }
        try (sink) {
            LlmResult<CompletionStream> started = client.stream(conversation(question).build(),
                piece -> sink.send(sse.newEvent(piece)).toCompletableFuture().join());
            if (started.isFailure()) {
                sendError(sink, sse, started.getError());
                return;
            }
            try (CompletionStream stream = started.get()) {
                LlmResult<JCompletion> reply = stream.await();
                if (reply.isFailure()) {
                    sendError(sink, sse, reply.getError());
                }
            }
        }
    }

    /** Ends the stream with an {@code error} event, so a failure is not mistaken for an empty answer. */
    private static void sendError(SseEventSink sink, Sse sse, LlmException error) {
        sink.send(sse.newEventBuilder().name("error").data(error.getKind() + ": " + error.getMessage()).build())
            .toCompletableFuture()
            .handle((sent, failure) -> sent) // a client that has gone cannot be told
            .join();
    }

    private static ConversationBuilder conversation(String question) {
        return ConversationBuilder.create()
            .system("You are a concise assistant.")
            .user(question);
    }

    /** A failure is the model's, not the caller's: report it as a gateway error, keeping a rate limit visible. */
    private static int statusOf(LlmException error) {
        return switch (error.getKind()) {
            case RATE_LIMIT -> 429;
            case TIMEOUT -> 504;
            default -> 502;
        };
    }
}
