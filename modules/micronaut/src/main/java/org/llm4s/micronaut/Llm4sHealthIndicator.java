package org.llm4s.micronaut;

import io.micronaut.context.BeanProvider;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.async.publisher.AsyncSingleResultPublisher;
import io.micronaut.health.HealthStatus;
import io.micronaut.management.health.indicator.HealthIndicator;
import io.micronaut.management.health.indicator.HealthResult;
import io.micronaut.management.health.indicator.annotation.Readiness;
import io.micronaut.scheduling.TaskExecutors;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.llm4s.javaapi.ConversationBuilder;
import org.llm4s.javaapi.JCompletionOptions;
import org.llm4s.javaapi.JLlmClient;
import org.reactivestreams.Publisher;

/**
 * The {@code llm4s} entry of {@code /health} and {@code /health/readiness}, in an application with
 * {@code micronaut-management}.
 *
 * <p>By default it makes no provider call: UP with {@code probe=disabled} means the default client was built from its
 * configuration, not that the provider answers. With {@code llm4s.health.probe=true} it sends a one-token completion,
 * waits at most {@code llm4s.health.probe-timeout} and reuses the outcome for {@code llm4s.health.probe-ttl}; a probe
 * that fails or is too slow is DOWN. {@code llm4s.health.enabled=false} registers none.
 */
@Singleton
@Readiness
@Requires(classes = HealthIndicator.class)
@Requires(property = "llm4s.enabled", notEquals = "false")
@Requires(property = "llm4s.health.enabled", notEquals = "false")
class Llm4sHealthIndicator implements HealthIndicator {

    private static final Pattern TOKEN_LIKE =
        Pattern.compile("(?i)\\b(?:sk|pk|key|token)[-_][A-Za-z0-9_\\-]{8,}|Bearer\\s+\\S+");

    private final BeanProvider<JLlmClient> client;
    private final Llm4sProperties properties;
    private final Llm4sHealthSettings settings;
    private final ExecutorService executor;

    /** Held while probing, so that checks arriving together share one call. */
    private final ReentrantLock probing = new ReentrantLock();
    private HealthResult cached;
    private long cachedAtNanos;

    Llm4sHealthIndicator(BeanProvider<JLlmClient> client, Llm4sProperties properties, Llm4sHealthSettings settings,
                         @Named(TaskExecutors.BLOCKING) ExecutorService executor) {
        this.client = client;
        this.properties = properties;
        this.settings = settings;
        this.executor = executor;
    }

    @Override
    public Publisher<HealthResult> getResult() {
        return new AsyncSingleResultPublisher<>(executor, this::check);
    }

    private HealthResult check() {
        JLlmClient built;
        try {
            built = client.get();
        } catch (RuntimeException e) {
            return result(HealthStatus.DOWN, Map.of("error", redact(rootMessage(e))));
        }
        if (!settings.probe()) {
            return result(HealthStatus.UP, Map.of("probe", "disabled"));
        }
        probing.lock();
        try {
            if (cached == null || System.nanoTime() - cachedAtNanos >= settings.probeTtl().toNanos()) {
                HealthResult probed = probe(built);
                // an interrupt is a fact about this thread, not about the provider: it is not reused
                if (Thread.currentThread().isInterrupted()) {
                    return probed;
                }
                cached = probed;
                cachedAtNanos = System.nanoTime();
            }
            return cached;
        } finally {
            probing.unlock();
        }
    }

    private HealthResult probe(JLlmClient built) {
        CompletableFuture<String> answer = built.completeAsync(
            ConversationBuilder.create().user("ping").build(), JCompletionOptions.builder().maxTokens(1).build());
        try {
            answer.get(settings.probeTimeout().toNanos(), TimeUnit.NANOSECONDS);
            return result(HealthStatus.UP, Map.of("probe", "ok"));
        } catch (TimeoutException e) {
            answer.cancel(true);
            return result(HealthStatus.DOWN, Map.of("probe", "timeout",
                "error", "no answer within " + settings.probeTimeout().toMillis() + " ms"));
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return result(HealthStatus.DOWN,
                Map.of("probe", "failed", "error", redact(String.valueOf(cause.getMessage()))));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            answer.cancel(true);
            return result(HealthStatus.DOWN, Map.of("probe", "cancelled"));
        }
    }

    private HealthResult result(HealthStatus status, Map<String, String> outcome) {
        Map<String, String> details = new LinkedHashMap<>(properties.describeDefault());
        details.putAll(outcome);
        return HealthResult.builder("llm4s", status).details(details).build();
    }

    private static String rootMessage(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return String.valueOf(root.getMessage());
    }

    private static String redact(String message) {
        return TOKEN_LIKE.matcher(message).replaceAll("[redacted]");
    }
}
