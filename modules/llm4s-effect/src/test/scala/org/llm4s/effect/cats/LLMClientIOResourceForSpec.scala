package org.llm4s.effect.cats

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.types.ProviderModelTypes.ProviderName
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * `LLMClientIO.resourceFor` (#3159): a client for a named provider section, not only the default. The sections are
 * core's test `application.conf`, whose provider is the test-only `fixturechat`.
 */
class LLMClientIOResourceForSpec extends AnyFlatSpec with Matchers {

  "LLMClientIO.resourceFor" should "acquire a client for the named provider section" in {
    LLMClientIO.resourceFor[IO](ProviderName("fixturechat-main")).use(_ => IO.pure("acquired")).unsafeRunSync() shouldBe
      "acquired"
  }

  it should "fail with the configuration's error for a section that does not exist" in {
    val failed = LLMClientIO.resourceFor[IO](ProviderName("no-such-section")).use(_ => IO.unit).attempt.unsafeRunSync()
    failed.left.map(_.getMessage).swap.getOrElse("") should include("no-such-section")
  }
}
