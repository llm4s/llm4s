package org.llm4s.agent.service

import org.llm4s.agent.AgentId
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant

/**
 * [[Assistant]] and [[AssistantVersion]] are growth-safe (#3895): each setter is checked against `apply` with only its
 * field changed. `activeVersion` and `latestVersion` are both `Int`s, so they get different values here: a setter that
 * wrote the other one would still compile.
 */
class AssistantRecordsSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val id      = AssistantId.of("support-en").value
  private val agentId = AgentId.of("support").value
  private val created = Instant.parse("2026-12-06T10:00:00Z")
  private val later   = Instant.parse("2026-12-06T11:00:00Z")
  private val config  = AssistantConfig().withSystemPrompt("one")

  private def assistant(activeVersion: Int = 1, latestVersion: Int = 2, updatedAt: Instant = created): Assistant =
    Assistant(id, agentId, activeVersion, latestVersion, created, updatedAt)

  private def version(
    number: Int = 1,
    config: AssistantConfig = config,
    createdAt: Instant = created,
    activatedAt: Option[Instant] = None
  ): AssistantVersion = AssistantVersion(id, number, config, createdAt, activatedAt)

  "Assistant's setters" should "change their own field and nothing else" in {
    val a = assistant()
    a.withActiveVersion(5) shouldBe assistant(activeVersion = 5)
    a.withLatestVersion(7) shouldBe assistant(latestVersion = 7)
    a.withUpdatedAt(later) shouldBe assistant(updatedAt = later)
    a.withActiveVersion(5).withLatestVersion(7) shouldBe assistant(activeVersion = 5, latestVersion = 7)
  }

  "AssistantVersion's setters" should "change their own field and nothing else" in {
    val v     = version()
    val other = AssistantConfig().withSystemPrompt("two").withSetting("temperature", "0.2")
    v.withVersion(3) shouldBe version(number = 3)
    v.withConfig(other) shouldBe version(config = other)
    v.withCreatedAt(later) shouldBe version(createdAt = later)
    v.withActivatedAt(later) shouldBe version(activatedAt = Some(later))
  }

  "AssistantVersion.activatedAt" should "default to None, be set by value or Option, and be cleared with None" in {
    val staged = AssistantVersion(id, 1, config, created)
    staged.activatedAt shouldBe None
    staged shouldBe version()

    val active = staged.withActivatedAt(later)
    active shouldBe staged.withActivatedAt(Some(later))
    active.withActivatedAt(None) shouldBe staged
  }

  "hasBeenActive" should "follow activatedAt both ways" in {
    version().hasBeenActive shouldBe false
    version(activatedAt = Some(later)).hasBeenActive shouldBe true
    version(activatedAt = Some(later)).withActivatedAt(None).hasBeenActive shouldBe false
  }

  "The constructors and copy" should "stay private" in {
    assertDoesNotCompile("new Assistant(id, agentId, 1, 1, created, created)")
    assertDoesNotCompile("assistant().copy(activeVersion = 2)")
    assertDoesNotCompile("new AssistantVersion(id, 1, config, created, None)")
    assertDoesNotCompile("version().copy(version = 2)")
  }
}
