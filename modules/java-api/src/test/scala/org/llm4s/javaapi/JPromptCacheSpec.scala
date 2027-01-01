package org.llm4s.javaapi

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Tests for the [[JPromptCache]] Java wrapper.
 */
class JPromptCacheSpec extends AnyFlatSpec with Matchers {

  "default factory" should "return a JPromptCache instance" in {
    val cache = JPromptCache.defaults()
    cache should not be null
    cache.ttl shouldBe JPromptCacheTtl.SHORT // default scope has SYSTEM+TOOLS, SHORT
    cache.scopes should not be empty
    cache.scopes should contain(JPromptCacheScope.SYSTEM)
    cache.scopes should contain(JPromptCacheScope.TOOLS)
  }

  "custom factory" should "map scopes correctly" in {
    val scopeSet = new java.util.HashSet[JPromptCacheScope]()
    scopeSet.add(JPromptCacheScope.SYSTEM)
    scopeSet.add(JPromptCacheScope.TOOLS)
    val withTtl = JPromptCache.of(scopeSet, JPromptCacheTtl.SHORT)
    withTtl.ttl shouldBe JPromptCacheTtl.SHORT
    withTtl.scopes should contain(JPromptCacheScope.SYSTEM)
    withTtl.scopes should contain(JPromptCacheScope.TOOLS)
    withTtl.scopes.size shouldBe 2
  }

  it should "map all three scopes together" in {
    val allScopes = new java.util.HashSet[JPromptCacheScope]()
    allScopes.add(JPromptCacheScope.SYSTEM)
    allScopes.add(JPromptCacheScope.TOOLS)
    allScopes.add(JPromptCacheScope.CONVERSATION)
    val withAll = JPromptCache.of(allScopes, JPromptCacheTtl.LONG)
    withAll.ttl shouldBe JPromptCacheTtl.LONG
    withAll.scopes.size shouldBe 3
    withAll.scopes should contain(JPromptCacheScope.SYSTEM)
    withAll.scopes should contain(JPromptCacheScope.TOOLS)
    withAll.scopes should contain(JPromptCacheScope.CONVERSATION)
  }

  "equality" should "treat two equivalent configurations as equal" in {
    val cache1 = JPromptCache.defaults()
    val cache2 = JPromptCache.of(
      new java.util.HashSet[JPromptCacheScope]() {
        {
          add(JPromptCacheScope.SYSTEM)
          add(JPromptCacheScope.TOOLS)
        }
      },
      JPromptCacheTtl.SHORT
    )
    cache1 should equal(cache2)
  }

  it should "treat different configurations as not equal" in {
    val cache1 = JPromptCache.defaults()
    val cache2 = JPromptCache.of(
      new java.util.HashSet[JPromptCacheScope]() {
        add(JPromptCacheScope.CONVERSATION)
      },
      JPromptCacheTtl.LONG
    )
    (cache1 should not).equal(cache2)
  }

  "hash code" should "verify equal objects have equal hash codes" in {
    val cache1 = JPromptCache.defaults()
    val cache2 = JPromptCache.of(
      new java.util.HashSet[JPromptCacheScope]() {
        {
          add(JPromptCacheScope.SYSTEM)
          add(JPromptCacheScope.TOOLS)
        }
      },
      JPromptCacheTtl.SHORT
    )
    cache1.hashCode shouldBe cache2.hashCode
  }

  "toString" should "verify the string representation contains expected configuration" in {
    val cache = JPromptCache.defaults()
    val str   = cache.toString
    str should include("JPromptCache")
    str should include("scopes")
    str should include("ttl")
    str should include("System")
    str should include("Tools")
  }

  "custom factory validation" should "reject null scope set" in {
    intercept[NullPointerException] {
      JPromptCache.of(null, JPromptCacheTtl.SHORT)
    }
  }

  it should "reject null TTL" in {
    val emptySet = new java.util.HashSet[JPromptCacheScope]()
    intercept[NullPointerException] {
      JPromptCache.of(emptySet, null)
    }
  }

  it should "reject empty scope set" in {
    val emptySet = new java.util.HashSet[JPromptCacheScope]()
    intercept[IllegalArgumentException] {
      JPromptCache.of(emptySet, JPromptCacheTtl.SHORT)
    }
  }
}
