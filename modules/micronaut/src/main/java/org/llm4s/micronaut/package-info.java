/**
 * LLM4S in a Micronaut 4 application: clients, an embedding client, an agent, a health indicator and metrics as beans,
 * configured by the {@code llm4s.*} properties.
 *
 * <p>The beans are of llm4s's Java types: inject {@link org.llm4s.javaapi.JLlmClient} for the default client,
 * {@code @Named("fast") JLlmClient} for section {@code fast} of {@code llm4s.providers},
 * {@link org.llm4s.javaapi.JEmbeddingClient} and {@link org.llm4s.javaapi.JAgent}. In a test, a bean of type
 * {@link org.llm4s.javaapi.FakeLlmClient} answers in place of every client. The factories behind them are not API.
 */
package org.llm4s.micronaut;
