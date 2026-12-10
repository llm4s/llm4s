package org.llm4s.agent.delegation

import org.llm4s.agent.harness.GeneralPurposeConfig
import org.llm4s.error.ValidationError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class BackgroundConfigSpec extends AnyFlatSpec with Matchers with EitherValues {
  "BackgroundConfig" should "default to the accepted bounds and expose immutable setters" in {
    val c = BackgroundConfig()
    c.maxBackgroundTasks shouldBe 8
    c.maxLifetime shouldBe 1.hour
    c.maxWait shouldBe 60.seconds
    c.resultTtl shouldBe 24.hours
    c.notifyParent shouldBe false

    val changed = c
      .withMaxBackgroundTasks(3)
      .withMaxLifetime(2.minutes)
      .withMaxWait(4.seconds)
      .withResultTtl(5.hours)
      .withNotifyParent(true)
    changed.maxBackgroundTasks shouldBe 3
    changed.maxLifetime shouldBe 2.minutes
    changed.maxWait shouldBe 4.seconds
    changed.resultTtl shouldBe 5.hours
    changed.notifyParent shouldBe true
    c shouldBe BackgroundConfig.default
    changed.validated.value shouldBe changed
  }

  it should "aggregate every non-positive value" in {
    val bad     = BackgroundConfig(0, Duration.Zero, -1.second, Duration.Zero, false)
    val invalid = bad.validated.left.value.asInstanceOf[ValidationError]
    invalid.violations should have size 4
    invalid.violations.head shouldBe "maxBackgroundTasks must be positive, was 0"
    invalid.violations.map(_.takeWhile(_ != ' ')).toSet shouldBe Set(
      "maxBackgroundTasks",
      "maxLifetime",
      "maxWait",
      "resultTtl"
    )
    (DelegationConfig()
      .withBackground(bad)
      .validated
      .left
      .value
      .asInstanceOf[ValidationError]
      .violations should contain).allOf(
      "maxBackgroundTasks must be positive, was 0",
      "maxLifetime must be positive, was 0 days"
    )
  }

  "DelegationConfig and GeneralPurposeConfig" should "keep old applies and forward background setters" in {
    val old = DelegationConfig(1, 2, 3, 64, 4)
    old.background shouldBe None
    old.withBackground(BackgroundConfig()).background shouldBe Some(BackgroundConfig())
    old.withBackground(Some(BackgroundConfig())).background shouldBe Some(BackgroundConfig())
    old.withBackground(None).background shouldBe None
    DelegationConfig(1, 2, 3, 64, 4, Some(BackgroundConfig())).background shouldBe defined

    val general = GeneralPurposeConfig("d", org.llm4s.agent.harness.PromptMode.Replace("p"), None, Inheritance.none)
    general.background shouldBe false
    general.withBackground().background shouldBe true
  }
}
