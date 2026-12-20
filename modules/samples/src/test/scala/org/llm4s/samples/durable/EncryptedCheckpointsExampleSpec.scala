package org.llm4s.samples.durable

import org.llm4s.agent.encryption.{ EncryptionError, KeyId }
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import EncryptedCheckpointsExample.{ FirstKeyId, SecondKeyId, Secret, sealedByKey }

class EncryptedCheckpointsExampleSpec extends AnyFunSuite with Matchers {
  private val result = EncryptedCheckpointsExample.run().fold(error => fail(error.formatted), identity)

  test("the raw store never holds what the user said in plain") {
    // fails if the agent's runtime writes to the raw store instead of through the encrypting checkpointer
    (result.rawStore should not).include(Secret)
    (result.rawStore should not).include("4417")
    sealedByKey(result.first.raw).map(_._1) shouldBe Vector(FirstKeyId)
  }

  test("reading through the encrypting checkpointer gives the message back") {
    result.first.read should include(Secret)
  }

  test("after the rotation the newest checkpoint is sealed with the second key, and the first turn still reads") {
    result.second.id should not be result.first.id
    sealedByKey(result.second.raw).map(_._1) shouldBe Vector(SecondKeyId)
    result.firstAfterRotation should include(Secret)
  }

  test("a key source without the retired key cannot read the first turn") {
    result.withoutRetired shouldBe Left(EncryptionError.UnknownKey(KeyId(FirstKeyId)))
  }
}
