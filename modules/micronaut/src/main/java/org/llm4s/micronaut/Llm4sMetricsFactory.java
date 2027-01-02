package org.llm4s.micronaut;

import io.micrometer.core.instrument.MeterRegistry;
import io.micronaut.context.annotation.Factory;
import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import org.llm4s.metrics.MetricsCollector;
import org.llm4s.metrics.MicrometerMetrics;

/**
 * Records the clients' calls in the application's {@link MeterRegistry}, when it has one and has
 * {@code llm4s-observability-micrometer}. The application's own {@code MetricsCollector} beans are told too.
 */
@Factory
@Requires(classes = {MeterRegistry.class, MicrometerMetrics.class})
class Llm4sMetricsFactory {

    @Singleton
    @Requires(beans = MeterRegistry.class)
    MetricsCollector micrometerMetrics(MeterRegistry registry) {
        return new MicrometerMetrics(registry);
    }
}
