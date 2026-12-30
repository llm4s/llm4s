package org.llm4s.javaapi;

import java.nio.file.Path;
import java.time.Duration;
import org.llm4s.metrics.MetricsCollector;

/**
 * Builds a {@link JLlmClient} for an OpenAI-compatible server (vLLM, LM Studio, LiteLLM, a gateway and so on) in code, with no {@code application.conf} and no Scala type: start
 * with {@link Llm4s#openAiCompatible()}, set what the call needs and {@link #build()} it.
 *
 * <pre>{@code
 * LlmResult<JLlmClient> client = Llm4s.openAiCompatible()
 *     .baseUrl("http://localhost:8000/v1")
 *     .model("local-model")
 *     .build();
 * }</pre>
 *
 * <p>{@code baseUrl} and {@code model} are required; everything else has the default the library's own configuration gives
 * it. Immutable: every method returns a new builder, so one can be shared, and forked into several clients. A
 * setter never throws: a value that is missing or out of range makes {@link #build()} return a failed result of
 * kind {@code VALIDATION} that names the field.
 */
public final class OpenAiCompatibleClientBuilder {

  private final ClientSettings settings;

  OpenAiCompatibleClientBuilder(ClientSettings settings) {
    this.settings = settings;
  }

  /**
   * The API key, sent as {@code Authorization: Bearer}. Never logged: this builder's {@code toString} prints it as {@code ***}. A {@code null} or blank
   * key is the same as none: many local servers need none.
   */
  public OpenAiCompatibleClientBuilder apiKey(String apiKey) {
    return new OpenAiCompatibleClientBuilder(settings.apiKey(apiKey));
  }

  /** The model to call, such as {@code local-model} - required; a {@code null} or blank model is the same as none. */
  public OpenAiCompatibleClientBuilder model(String model) {
    return new OpenAiCompatibleClientBuilder(settings.model(model));
  }

  /** The API's base URL, up to the path segment before {@code /chat/completions}, such as {@code http://localhost:8000/v1} - required; {@code null} or blank is the same as none. */
  public OpenAiCompatibleClientBuilder baseUrl(String baseUrl) {
    return new OpenAiCompatibleClientBuilder(settings.baseUrl(baseUrl));
  }

  /**
   * The model's context window in tokens, at least 1, instead of the one the library knows for the model (or guesses
   * from its name).
   */
  public OpenAiCompatibleClientBuilder contextWindow(int contextWindow) {
    return new OpenAiCompatibleClientBuilder(settings.contextWindow(contextWindow));
  }

  /** The tokens of the context window kept for the reply, at least 0, instead of the library's figure for the model. */
  public OpenAiCompatibleClientBuilder reserveCompletion(int reserveCompletion) {
    return new OpenAiCompatibleClientBuilder(settings.reserveCompletion(reserveCompletion));
  }

  /** How long a call may take, more than zero; {@code null} for the provider's default. */
  public OpenAiCompatibleClientBuilder requestTimeout(Duration requestTimeout) {
    return new OpenAiCompatibleClientBuilder(settings.requestTimeout(requestTimeout));
  }

  /** How long a streamed call may go without a chunk, more than zero; {@code null} for the provider's default. */
  public OpenAiCompatibleClientBuilder streamTimeout(Duration streamTimeout) {
    return new OpenAiCompatibleClientBuilder(settings.streamTimeout(streamTimeout));
  }

  /**
   * Where the client reports every call - request outcome, duration, tokens and cost - such as a
   * {@code MicrometerMetrics} from {@code llm4s-observability-micrometer} over the application's
   * {@code MeterRegistry}, as {@link Llm4s#createClient(org.llm4s.llmconnect.config.ProviderConfig, MetricsCollector)}
   * does for a config object; {@code null}, the default, records nothing.
   */
  public OpenAiCompatibleClientBuilder metrics(MetricsCollector metrics) {
    return new OpenAiCompatibleClientBuilder(settings.metrics(metrics));
  }

  /**
   * Sends a call again after a failure that may pass, such as a rate limit, a timeout or a 5xx, as {@code retry} says;
   * {@code null}, the default, never does. The provider's {@code Retry-After} is waited for (see {@link JRetry}). A
   * streamed call is not sent again once its first chunk has arrived.
   */
  public OpenAiCompatibleClientBuilder retry(JRetry retry) {
    return new OpenAiCompatibleClientBuilder(settings.reliability(settings.reliability.retry(retry)));
  }

  /**
   * Stops calling a provider that keeps failing, as {@code circuitBreaker} says: while the circuit is open, a call fails
   * at once and no request is sent. {@code null}, the default, calls it every time.
   */
  public OpenAiCompatibleClientBuilder circuitBreaker(JCircuitBreaker circuitBreaker) {
    return new OpenAiCompatibleClientBuilder(settings.reliability(settings.reliability.circuitBreaker(circuitBreaker)));
  }

  /**
   * How long the attempts of one call and the waits between them may take together, more than zero; {@code null}, the
   * default, for no limit. No attempt starts, and no wait begins, that would pass it. It does not stop an attempt that is
   * running, which {@link #requestTimeout} bounds, so it matters only with {@link #retry}.
   */
  public OpenAiCompatibleClientBuilder deadline(Duration deadline) {
    return new OpenAiCompatibleClientBuilder(settings.reliability(settings.reliability.deadline(deadline)));
  }

  /**
   * A header sent with every request, such as a gateway's tenant id; a {@code null} value removes it, and a
   * {@code null} name changes nothing. Values are kept out of this builder's {@code toString}, which lists header
   * names only, since a header can carry a credential too.
   */
  public OpenAiCompatibleClientBuilder header(String name, String value) {
    return name == null ? this : new OpenAiCompatibleClientBuilder(settings.header(name, value));
  }

  /**
   * The HTTP proxy every request goes through, such as {@code http://proxy.corp:3128}, as {@code llm4s.http.proxy.url}
   * sets it for a configured provider: an {@code http} proxy, with its port; {@code null}, the default, for none. A
   * {@code user:password@} in the URL is the proxy's credentials. Checked at {@link #build()}, which returns a failed
   * result of kind {@code VALIDATION} for a URL it cannot use.
   */
  public OpenAiCompatibleClientBuilder proxy(String url) {
    return new OpenAiCompatibleClientBuilder(settings.network(settings.network.proxy(url)));
  }

  /**
   * The proxy's Basic credentials, answered only to the proxy's own challenge. Never logged: this builder's
   * {@code toString} prints the password as {@code ***}.
   */
  public OpenAiCompatibleClientBuilder proxyCredentials(String username, String password) {
    return new OpenAiCompatibleClientBuilder(settings.network(settings.network.proxyCredentials(username, password)));
  }

  /**
   * The hosts reached directly, not through the proxy: a name ({@code localhost}), a domain suffix
   * ({@code *.internal}), a prefix ({@code 10.*}) or {@code *}. Replaces the default, the loopback addresses.
   * A {@code null} or blank host is ignored.
   */
  public OpenAiCompatibleClientBuilder nonProxyHosts(String... hosts) {
    return new OpenAiCompatibleClientBuilder(settings.network(settings.network.nonProxyHosts(hosts)));
  }

  /**
   * A trust store (PKCS12 or JKS) of CA certificates to trust in addition to the JDK's, such as the corporate CA that
   * re-signs traffic behind TLS inspection; {@code password} may be {@code null}. A store that cannot be read makes
   * {@link #build()} return a failed result of kind {@code VALIDATION} naming it.
   */
  public OpenAiCompatibleClientBuilder trustStore(Path path, String password) {
    return new OpenAiCompatibleClientBuilder(settings.network(settings.network.trustStore(path, password)));
  }

  /** A key store (PKCS12 or JKS) holding the client certificate a gateway requiring mutual TLS asks for. */
  public OpenAiCompatibleClientBuilder keyStore(Path path, String password) {
    return new OpenAiCompatibleClientBuilder(settings.network(settings.network.keyStore(path, password)));
  }

  /**
   * The client, or why there is none: a required field that is missing, or a value out of range, is a failed result
   * of kind {@code VALIDATION} naming the field. Sends no request and never throws.
   */
  public LlmResult<JLlmClient> build() {
    return ClientBuilds.openAiCompatible(settings);
  }

  /** The fields set so far, the API key as {@code ***} and headers by name only. */
  @Override
  public String toString() {
    return settings.describe("OpenAiCompatibleClientBuilder");
  }
}
