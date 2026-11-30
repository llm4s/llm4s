package org.llm4s.quarkus.runtime;

import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import org.llm4s.metrics.MetricsCollector;
import org.llm4s.metrics.MicrometerMetrics;

/**
 * The {@link MetricsCollector} that records llm4s's request, token, cost and error metrics in Quarkus's
 * {@link MeterRegistry}, so they appear next to the application's other metrics (on {@code /q/metrics} with the
 * Prometheus registry). The extension registers it only when the application has both quarkus-micrometer and
 * llm4s-observability-micrometer; it is a default bean, so an unqualified {@code MetricsCollector} of the application's
 * own replaces it.
 */
public class Llm4sMetricsProducer {

    @Produces
    @Singleton
    @DefaultBean
    MetricsCollector llm4sMetrics(MeterRegistry registry) {
        return new MicrometerMetrics(registry);
    }
}
