package org.llm4s.javaapi

import org.llm4s.llmconnect.model.PromptCache

import java.util.{ Objects, Set => JSet }
import scala.jdk.CollectionConverters._

/**
 * Asks the provider to cache the start of the request on its side, so a later request with the same start reads it
 * from the cache at a lower price and latency.
 *
 * Set with {@link JCompletionOptions.Builder#promptCache(JPromptCache)}.
 */
final class JPromptCache private (token: FacadeToken, private[javaapi] val underlying: PromptCache) {

  FacadeToken.check(token, "JPromptCache")

  /** Returns the scopes of this prompt cache. */
  def scopes: JSet[JPromptCacheScope] =
    underlying.scope.map(JPromptCache.toJava).asJava

  /** Returns the TTL of this prompt cache. */
  def ttl: JPromptCacheTtl = JPromptCache.toJava(underlying.ttl)

  override def equals(other: Any): Boolean = other match {
    case that: JPromptCache => underlying == that.underlying
    case _                  => false
  }

  override def hashCode: Int = underlying.hashCode

  override def toString: String =
    s"JPromptCache(scopes=${JPromptCache.describeScopes(underlying.scope)}, ttl=${underlying.ttl})"
}

object JPromptCache {

  /** The system prompt and the tools, for the short lifetime: what most repeated requests share. */
  def defaults(): JPromptCache = new JPromptCache(FacadeToken.INSTANCE, PromptCache.default)

  /**
   * Creates a [[JPromptCache]] with the given scopes and TTL.
   *
   * @param scopes what to cache; must not be null or empty
   * @param ttl how long the provider keeps it; must not be null
   * @throws NullPointerException if scopes or ttl is null
   * @throws IllegalArgumentException if scopes is empty
   */
  def of(scopes: JSet[JPromptCacheScope], ttl: JPromptCacheTtl): JPromptCache = {
    Objects.requireNonNull(scopes, "scopes must not be null")
    Objects.requireNonNull(ttl, "ttl must not be null")
    if (scopes.isEmpty) throw new IllegalArgumentException("scopes must not be empty")
    new JPromptCache(FacadeToken.INSTANCE, PromptCache(toScala(scopes), toCore(ttl)))
  }

  private[javaapi] def from(cache: PromptCache): JPromptCache =
    new JPromptCache(FacadeToken.INSTANCE, cache)

  private def toCore(scope: JPromptCacheScope): PromptCache.Scope = scope match {
    case JPromptCacheScope.SYSTEM       => PromptCache.Scope.System
    case JPromptCacheScope.TOOLS        => PromptCache.Scope.Tools
    case JPromptCacheScope.CONVERSATION => PromptCache.Scope.Conversation
  }

  private def toCore(ttl: JPromptCacheTtl): PromptCache.Ttl = ttl match {
    case JPromptCacheTtl.SHORT => PromptCache.Ttl.Short
    case JPromptCacheTtl.LONG  => PromptCache.Ttl.Long
  }

  private def toJava(scope: PromptCache.Scope): JPromptCacheScope = scope match {
    case PromptCache.Scope.System       => JPromptCacheScope.SYSTEM
    case PromptCache.Scope.Tools        => JPromptCacheScope.TOOLS
    case PromptCache.Scope.Conversation => JPromptCacheScope.CONVERSATION
  }

  private def toJava(ttl: PromptCache.Ttl): JPromptCacheTtl = ttl match {
    case PromptCache.Ttl.Short => JPromptCacheTtl.SHORT
    case PromptCache.Ttl.Long  => JPromptCacheTtl.LONG
  }

  private def toScala(scopes: JSet[JPromptCacheScope]): Set[PromptCache.Scope] =
    scopes.asScala.map(toCore).toSet

  private def describeScopes(scopes: Set[PromptCache.Scope]): String =
    scopes.map(_.toString).toSeq.sorted.mkString("{", ", ", "}")
}
