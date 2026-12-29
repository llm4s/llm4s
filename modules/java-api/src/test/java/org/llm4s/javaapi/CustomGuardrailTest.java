package org.llm4s.javaapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Guardrails written in Java (#4500), as a user's JUnit tests; {@code JAgentBuilderSpec} runs each method. */
final class CustomGuardrailTest {

    private static final JGuardrail NO_SECRETS = JGuardrails.custom("NoSecrets", text ->
        text.contains("password") ? JGuardrailResult.block("It mentions a password") : JGuardrailResult.pass());

    private static final JGuardrail MASK_DIGITS = JGuardrails.custom("MaskDigits", text ->
        JGuardrailResult.replace(text.replaceAll("\\d", "#")));

    private static JAgent guardingInput(FakeLlmClient model, JGuardrail... guardrails) {
        return Llm4s.agentBuilder("guarded", model.client()).inputGuardrails(List.of(guardrails)).build().get();
    }

    private static JAgent guardingOutput(FakeLlmClient model, JGuardrail... guardrails) {
        return Llm4s.agentBuilder("guarded", model.client()).outputGuardrails(List.of(guardrails)).build().get();
    }

    @Test
    void anInputGuardrailBlocksAQuery() {
        FakeLlmClient model = FakeLlmClient.replying("fine");
        JAgent agent = guardingInput(model, NO_SECRETS);

        JAgentStatus status = agent.run("my password is x").get().status();
        assertEquals(AgentStatusKind.BLOCKED, status.kind());
        assertEquals(Optional.of("NoSecrets"), status.guardrail());
        assertTrue(status.reason().orElseThrow().contains("It mentions a password"));
        assertEquals(0, model.callCount());

        assertEquals(Optional.of("fine"), agent.run("hello").get().answer());
    }

    @Test
    void anInputGuardrailRewritesAQuery() {
        FakeLlmClient model = FakeLlmClient.replying("fine");
        JAgentResult result = guardingInput(model, MASK_DIGITS).run("card 1234").get();
        assertEquals(Optional.of("card ####"), model.lastPrompt());
        assertEquals("card ####", result.messages().get(0).content());
    }

    @Test
    void anOutputGuardrailReplacesTheAnswer() {
        JAgentResult result = guardingOutput(FakeLlmClient.replying("call 555"), MASK_DIGITS).run("Number?").get();
        assertEquals(AgentStatusKind.COMPLETED, result.status().kind());
        assertEquals(Optional.of("call ###"), result.answer());
        assertTrue(result.messages().stream().noneMatch(m -> m.content().contains("555")));
    }

    @Test
    void anOutputGuardrailBlocksTheAnswer() {
        JAgentResult result =
            guardingOutput(FakeLlmClient.replying("the password is x"), NO_SECRETS).run("Tell me").get();
        assertEquals(AgentStatusKind.BLOCKED, result.status().kind());
        assertEquals(Optional.empty(), result.answer());
        assertTrue(result.messages().stream().noneMatch(m -> m.content().contains("password is x")));
    }

    @Test
    void aGuardrailSeesWhatTheOneBeforeItLeft() {
        JGuardrail noDigits = JGuardrails.custom("NoDigits", text ->
            text.matches(".*\\d.*") ? JGuardrailResult.block("It has a digit") : JGuardrailResult.pass());
        FakeLlmClient model = FakeLlmClient.replying("fine");
        assertEquals(
            AgentStatusKind.COMPLETED, guardingInput(model, MASK_DIGITS, noDigits).run("a1").get().status().kind());
    }

    /** A check that could not decide fails the turn: nothing is let through, and it is not a refusal. */
    @Test
    void aCheckThatThrowsOrReturnsNullFailsTheTurn() {
        JGuardrail throwing = JGuardrails.custom("Throwing", text -> {
            throw new java.io.IOException("word list unreachable");
        });
        FakeLlmClient model = FakeLlmClient.replying("unseen");
        LlmResult<JAgentResult> thrown = guardingInput(model, throwing).run("hello");
        assertTrue(thrown.isFailure());
        assertTrue(thrown.getError().getMessage().contains("word list unreachable"));

        LlmResult<JAgentResult> nothing =
            guardingInput(model, JGuardrails.custom("Nothing", text -> null)).run("hello");
        assertTrue(nothing.isFailure());
        assertTrue(nothing.getError().getMessage().contains("'Nothing' returned null"));
        assertEquals(0, model.callCount());

        assertTrue(guardingOutput(FakeLlmClient.replying("unseen"), throwing).run("hello").isFailure());
    }

    /** Java's regex engine recurses for some patterns: a long query overflows its stack, and run still never throws. */
    @Test
    void aCheckThatOverflowsTheStackFailsTheTurn() {
        Pattern words = Pattern.compile("(?:\\w|\\s)*secret");
        JGuardrail regex = JGuardrails.custom("Regex", text ->
            words.matcher(text).find() ? JGuardrailResult.block("secret") : JGuardrailResult.pass());
        FakeLlmClient model = FakeLlmClient.replying("fine");
        JAgent agent = guardingInput(model, regex);

        LlmResult<JAgentResult> result = agent.run("a".repeat(200_000));
        assertTrue(result.isFailure());
        assertTrue(result.getError().getMessage().contains("'Regex' overflowed the stack"));
        assertEquals(0, model.callCount());

        assertEquals(Optional.of("fine"), agent.run("hello").get().answer());
    }

    /** An answer's check that could not decide leaves the turn open: refused until recover, which checks it again. */
    @Test
    void aTurnThatFailsOnItsAnswerWaitsForRecover() {
        AtomicBoolean down = new AtomicBoolean(false);
        JGuardrail flaky = JGuardrails.custom("Flaky", text -> {
            if (down.get()) {
                throw new java.io.IOException("word list unreachable");
            }
            return JGuardrailResult.pass();
        });
        JAgent agent = guardingOutput(FakeLlmClient.replying("one", "two", "three"), flaky);
        JAgentResult first = agent.run("1").get();

        down.set(true);
        assertTrue(agent.continueConversation(first, "2").isFailure());
        down.set(false);
        LlmException refused = agent.continueConversation(first, "3").getError();
        assertTrue(refused.getMessage().contains("incomplete execution"), refused.getMessage());

        JAgentResult recovered = agent.recover(first.threadId()).get();
        assertEquals(Optional.of("two"), recovered.answer());
        assertEquals(Optional.of("three"), agent.continueConversation(recovered, "3").get().answer());
    }

    @Test
    void aBlankReplacementIsAFailedResult() {
        JGuardrail blank = JGuardrails.custom("Blank", text -> JGuardrailResult.replace(" "));
        LlmResult<JAgentResult> query = guardingInput(FakeLlmClient.replying("fine"), blank).run("hello");
        assertEquals(LlmErrorKind.VALIDATION, query.getError().getKind());
        LlmResult<JAgentResult> answer = guardingOutput(FakeLlmClient.replying("fine"), blank).run("hello");
        assertEquals(LlmErrorKind.VALIDATION, answer.getError().getKind());
    }

    /** {@code join()} and {@code get()} wrap the judge's error in an exception of their own. */
    @Test
    void anAsynchronousJudgesFailedCallKeepsItsKind() {
        JGuardrail joined = JGuardrails.custom("Joined", text ->
            JGuardrailResult.block(rateLimited().completeAsync(text).join()));
        JGuardrail got = JGuardrails.custom("Got", text ->
            JGuardrailResult.block(rateLimited().completeAsync(text).get()));
        for (JGuardrail judged : List.of(joined, got)) {
            LlmResult<JAgentResult> result = guardingInput(FakeLlmClient.replying("unseen"), judged).run("hello");
            assertEquals(LlmErrorKind.RATE_LIMIT, result.getError().getKind(), judged.name());
        }

        JGuardrail other = JGuardrails.custom("Other", text -> {
            throw new CompletionException(new IllegalStateException("a bug"));
        });
        assertEquals(LlmErrorKind.OTHER,
            guardingInput(FakeLlmClient.replying("unseen"), other).run("hello").getError().getKind());
    }

    private static JLlmClient rateLimited() {
        return FakeLlmClient.builder().failWith(LlmErrorKind.RATE_LIMIT, "slow down").build().client();
    }

    /** A judge's failed call keeps its own error, so a caller can tell a rate limit from a bug in the check. */
    @Test
    void aJudgesFailedCallFailsTheTurnWithItsError() {
        JLlmClient judge = FakeLlmClient.builder().failWith(LlmErrorKind.RATE_LIMIT, "slow down").build().client();
        JGuardrail judged = JGuardrails.custom("Judge", text ->
            judge.complete(text).get().equals("yes") ? JGuardrailResult.pass() : JGuardrailResult.block("no"));
        LlmResult<JAgentResult> result = guardingInput(FakeLlmClient.replying("unseen"), judged).run("hello");
        assertTrue(result.isFailure());
        assertTrue(result.getError().getMessage().contains("'Judge' could not decide"));
        assertEquals(LlmErrorKind.RATE_LIMIT, result.getError().getKind());
    }

    /** The guide's agent: Java checks on the query and the answer, the last asking a model for a {@code Verdict}. */
    @Test
    void theGuidesJudgeDecidesOnTheAnswer() {
        FakeLlmClient allowing = FakeLlmClient.replying("{\"allowed\": true, \"reason\": \"\"}");
        JAgent allowed = GuideSnippets.customGuardrails(FakeLlmClient.replying("call 555").client(), allowing.client());
        assertEquals(Optional.of("call ###"), allowed.run("Number?").get().answer());
        assertEquals(Optional.of("call ###"), allowing.lastPrompt());
        assertEquals("NoSecrets", allowed.run("my password").get().status().guardrail().orElseThrow());

        FakeLlmClient refusing = FakeLlmClient.replying("{\"allowed\": false, \"reason\": \"It advises suing\"}");
        JAgentStatus status = GuideSnippets.customGuardrails(FakeLlmClient.replying("Sue them").client(), refusing.client())
            .run("What now?").get().status();
        assertEquals(AgentStatusKind.BLOCKED, status.kind());
        assertEquals(Optional.of("NoLegalAdvice"), status.guardrail());
        assertTrue(status.reason().orElseThrow().contains("It advises suing"));

        // a reply that does not fit the record is a refusal
        JLlmClient rambling = FakeLlmClient.replying("I would say yes").client();
        assertEquals(
            Optional.of("NoLegalAdvice"),
            GuideSnippets.customGuardrails(FakeLlmClient.replying("Hi").client(), rambling)
                .run("Hello").get().status().guardrail());
    }

    @Test
    void anInterruptedCheckCancelsTheTurn() {
        JGuardrail waiting = JGuardrails.custom("Waiting", text -> {
            throw new InterruptedException("stop");
        });
        LlmResult<JAgentResult> result = guardingInput(FakeLlmClient.replying("unseen"), waiting).run("hello");
        boolean interrupted = Thread.interrupted();
        assertTrue(result.isFailure());
        assertTrue(interrupted, "the interrupt flag is restored");
    }

    @Test
    void anInvalidGuardrailIsRefusedByBuild() {
        JGuardrailCheck passing = text -> JGuardrailResult.pass();
        assertTrue(refusal(JGuardrails.custom(null, passing)).contains("name"));
        assertTrue(refusal(JGuardrails.custom(" ", passing)).contains("name"));
        assertTrue(refusal(JGuardrails.custom("a", null)).contains("check"));
    }

    private static String refusal(JGuardrail guardrail) {
        JLlmClient client = FakeLlmClient.replying("unused").client();
        return Llm4s.agentBuilder("a", client).inputGuardrails(List.of(guardrail)).build().getError().getMessage();
    }

    @Test
    void aResultIsAValue() {
        JGuardrailResult blocked = JGuardrailResult.block("why");
        assertEquals(JGuardrailResult.block("why"), blocked);
        assertEquals(JGuardrailResult.block("why").hashCode(), blocked.hashCode());
        assertNotEquals(JGuardrailResult.replace("why"), blocked);
        assertFalse(JGuardrailResult.pass().equals("pass"));
        assertEquals(Optional.of("why"), blocked.reason());
        assertEquals(Optional.empty(), blocked.replacement());
        assertEquals(Optional.of("new"), JGuardrailResult.replace("new").replacement());
        assertEquals("JGuardrailResult.block(why)", blocked.toString());
        assertEquals("JGuardrailResult.replace(new)", JGuardrailResult.replace("new").toString());
        assertEquals("JGuardrailResult.pass()", JGuardrailResult.pass().toString());
    }
}
