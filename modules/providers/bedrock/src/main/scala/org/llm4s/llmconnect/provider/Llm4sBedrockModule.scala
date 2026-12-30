package org.llm4s.llmconnect.provider

import org.llm4s.llmconnect.spi.{ EmbeddingProviderDescriptor, Llm4sProviderModule, ProviderDescriptor }

/**
 * Registers what `llm4s-bedrock` supplies under the id `bedrock`: the chat provider and the embedding
 * provider. Chat and embedding ids are separate namespaces.
 *
 * Declared in this module's
 * `META-INF/services/org.llm4s.llmconnect.spi.Llm4sProviderModule`, so adding the
 * `llm4s-bedrock` dependency is all it takes for `ProviderRegistry.default` to resolve
 * `provider = "bedrock"` and `EMBEDDING_MODEL=bedrock/<model>`. Where discovery cannot run - a fat jar whose services files were
 * overwritten rather than merged - register it explicitly:
 *
 * {{{
 * given ProviderRegistry = ProviderRegistry.ofModules(new Llm4sBedrockModule)
 * }}}
 *
 * A `class` rather than an `object` because `java.util.ServiceLoader` instantiates the class
 * named in the services file through its public no-arg constructor.
 */
final class Llm4sBedrockModule extends Llm4sProviderModule:
  override def providers: Seq[ProviderDescriptor]                   = Seq(BedrockProvider)
  override def embeddingProviders: Seq[EmbeddingProviderDescriptor] = Seq(BedrockEmbeddingProvider)
