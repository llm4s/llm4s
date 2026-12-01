package org.llm4s.it.tags;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.scalatest.TagAnnotation;

/**
 * Not a tier: marks a {@link Docker} suite that needs Elasticsearch or OpenSearch.
 *
 * <p>Those two services take about 53 s of Integration Tests' container start-up and their suites the longest group of
 * tests, so CI starts them, and runs these suites, only when a change reaches {@code llm4s-vectorstore-elasticsearch}
 * or {@code llm4s-rag-testkit} or touches {@code modules/it} (#3188); otherwise it passes {@code -l} with this tag. {@code
 * it/itTierCheck} fails a {@code @Docker} suite that reads {@code ELASTICSEARCH_TEST_URL} or {@code
 * OPENSEARCH_TEST_URL} without this tag, and this tag on a suite that is not {@code @Docker}.
 */
@TagAnnotation
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE})
public @interface SearchEngines {}
