package org.llm4s.javaapi;

import java.time.Duration;
import java.util.StringJoiner;

/**
 * What a client builder has been told about failing calls (#4502): when to send one again, when to stop calling the
 * provider, and how long the attempts of one call may take together. Each is {@code null} until set, and one that is
 * not set does not apply. Immutable and package-private, as {@link ClientSettings} is, which holds one.
 */
final class ClientReliability {

  static final ClientReliability EMPTY = new ClientReliability(null, null, null);

  final JRetry retry;
  final JCircuitBreaker circuitBreaker;
  final Duration deadline;

  private ClientReliability(JRetry retry, JCircuitBreaker circuitBreaker, Duration deadline) {
    this.retry = retry;
    this.circuitBreaker = circuitBreaker;
    this.deadline = deadline;
  }

  ClientReliability retry(JRetry value) {
    return new ClientReliability(value, circuitBreaker, deadline);
  }

  ClientReliability circuitBreaker(JCircuitBreaker value) {
    return new ClientReliability(retry, value, deadline);
  }

  ClientReliability deadline(Duration value) {
    return new ClientReliability(retry, circuitBreaker, value);
  }

  /** Adds the settings that are set to a builder's {@code toString}. */
  void describe(StringJoiner fields) {
    if (retry != null) fields.add("retry=" + retry);
    if (circuitBreaker != null) fields.add("circuitBreaker=" + circuitBreaker);
    if (deadline != null) fields.add("deadline=" + deadline);
  }
}
