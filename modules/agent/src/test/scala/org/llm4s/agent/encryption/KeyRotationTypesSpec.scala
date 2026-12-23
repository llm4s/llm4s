package org.llm4s.agent.encryption

import org.llm4s.agent.graph.SweepPolicy
import org.llm4s.error.ValidationError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class KeyRotationTypesSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val k1 = KeyId("k1")
  private val k2 = KeyId("k2")
  private val k3 = KeyId("k3")

  private val inv1 = KeyInventory(Map(k1 -> 3L, k2 -> 1L), 2L)
  private val inv2 = KeyInventory(Map(k2 -> 4L, k3 -> 5L), 7L)

  "KeyInventory.empty" should "hold no keys and no plaintext" in {
    KeyInventory.empty shouldBe KeyInventory(Map.empty, 0L)
  }

  "KeyInventory ++" should "sum a shared key, keep the others and add the plaintext counts" in {
    inv1 ++ inv2 shouldBe KeyInventory(Map(k1 -> 3L, k2 -> 5L, k3 -> 5L), 9L)
  }

  it should "give the same counts in either order" in {
    inv2 ++ inv1 shouldBe inv1 ++ inv2
  }

  it should "leave an inventory unchanged when either side is empty" in {
    KeyInventory.empty ++ inv1 shouldBe inv1
    inv1 ++ KeyInventory.empty shouldBe inv1
  }

  "KeyInventory.keyIds" should "be the keys that have a count" in {
    inv1.keyIds shouldBe Set(k1, k2)
    KeyInventory.empty.keyIds shouldBe empty
  }

  "KeyInventory.onlyUnder" should "be true when every key is in the set and nothing is plaintext" in {
    KeyInventory(Map(k1 -> 3L, k2 -> 1L), 0L).onlyUnder(Set(k1, k2, k3)) shouldBe true
    KeyInventory(Map(k1 -> 3L), 0L).onlyUnder(Set(k1)) shouldBe true
  }

  it should "be true for the empty inventory, whatever the set" in {
    KeyInventory.empty.onlyUnder(Set.empty) shouldBe true
    KeyInventory.empty.onlyUnder(Set(k1)) shouldBe true
  }

  it should "be false when anything is still plaintext" in {
    KeyInventory(Map(k1 -> 3L), 1L).onlyUnder(Set(k1)) shouldBe false
    KeyInventory(Map.empty, 1L).onlyUnder(Set(k1)) shouldBe false
  }

  it should "be false when a key is outside the set" in {
    KeyInventory(Map(k1 -> 3L, k2 -> 1L), 0L).onlyUnder(Set(k1)) shouldBe false
  }

  "KeyInventory setters" should "each change only their own field" in {
    inv1.withSealedWith(Map(k3 -> 9L)) shouldBe KeyInventory(Map(k3 -> 9L), 2L)
    inv1.withPlaintext(0L) shouldBe KeyInventory(Map(k1 -> 3L, k2 -> 1L), 0L)
  }

  "RewrapPolicy()" should "default to the sweep batch size, a 5 second budget and a 1 minute claim" in {
    val policy = RewrapPolicy()
    policy.batchSize shouldBe SweepPolicy.DefaultBatchSize
    policy.budget shouldBe 5.seconds
    policy.claimTtl shouldBe 1.minute
  }

  "RewrapPolicy setters" should "each change only their own field" in {
    val policy = RewrapPolicy()
    policy.withBatchSize(7) shouldBe RewrapPolicy(7, 5.seconds, 1.minute)
    policy.withBudget(2.seconds) shouldBe RewrapPolicy(SweepPolicy.DefaultBatchSize, 2.seconds, 1.minute)
    policy.withClaimTtl(30.seconds) shouldBe RewrapPolicy(SweepPolicy.DefaultBatchSize, 5.seconds, 30.seconds)
  }

  "RewrapPolicy.of" should "accept the bounds of the batch size" in {
    RewrapPolicy.of(batchSize = 1).value.batchSize shouldBe 1
    RewrapPolicy.of(batchSize = SweepPolicy.MaxBatchSize).value.batchSize shouldBe SweepPolicy.MaxBatchSize
  }

  it should "return the same policy as apply for valid values" in {
    RewrapPolicy.of(10, 3.seconds, 2.minutes).value shouldBe RewrapPolicy(10, 3.seconds, 2.minutes)
  }

  it should "refuse a batch size below 1 or above the maximum" in {
    RewrapPolicy.of(batchSize = 0).left.value shouldBe ValidationError(
      "rewrap",
      Seq(s"batchSize must be between 1 and ${SweepPolicy.MaxBatchSize}, was 0")
    )
    RewrapPolicy.of(batchSize = SweepPolicy.MaxBatchSize + 1).left.value shouldBe ValidationError(
      "rewrap",
      Seq(s"batchSize must be between 1 and ${SweepPolicy.MaxBatchSize}, was ${SweepPolicy.MaxBatchSize + 1}")
    )
  }

  it should "refuse a zero budget or claim TTL" in {
    RewrapPolicy.of(budget = Duration.Zero).left.value shouldBe ValidationError(
      "rewrap",
      Seq("budget must be positive, was 0 days")
    )
    RewrapPolicy.of(claimTtl = Duration.Zero).left.value shouldBe ValidationError(
      "rewrap",
      Seq("claimTtl must be positive, was 0 days")
    )
  }

  it should "name every problem at once" in {
    RewrapPolicy.of(batchSize = 0, budget = Duration.Zero).left.value shouldBe ValidationError(
      "rewrap",
      Seq(s"batchSize must be between 1 and ${SweepPolicy.MaxBatchSize}, was 0", "budget must be positive, was 0 days")
    )
  }

  "RewrapPolicy.apply" should "throw on an invalid value, from apply or a setter" in {
    an[IllegalArgumentException] should be thrownBy RewrapPolicy(batchSize = 0)
    an[IllegalArgumentException] should be thrownBy RewrapPolicy().withBatchSize(0)
    an[IllegalArgumentException] should be thrownBy RewrapPolicy().withClaimTtl(Duration.Zero)
  }
}
