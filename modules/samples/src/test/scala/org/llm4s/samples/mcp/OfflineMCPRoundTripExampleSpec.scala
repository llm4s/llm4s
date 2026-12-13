package org.llm4s.samples.mcp

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.Socket
import scala.util.Try

class OfflineMCPRoundTripExampleSpec extends AnyFlatSpec with Matchers {

  private def roundTrip(): OfflineMCPRoundTripExample.RoundTripResult =
    OfflineMCPRoundTripExample.run().fold(error => fail(error.formatted), identity)

  "OfflineMCPRoundTripExample" should "find the demo server's tools and convert 10 USD to 8.5 EUR" in {
    val result = roundTrip()

    result.toolNames shouldBe Vector("currency_convert", "get_weather")
    result.convertedAmount shouldBe 8.5
  }

  it should "give the scripted model the tool result on its second call, then end with its answer" in {
    val result = roundTrip()

    ujson.read(result.toolMessage)("converted_amount").num shouldBe 8.5
    result.answer shouldBe OfflineMCPRoundTripExample.Answer
  }

  it should "stop its server, so the port takes no connection, and run again straight after" in {
    val first = roundTrip()

    Try(new Socket("127.0.0.1", first.port).close()).isFailure shouldBe true
    roundTrip().convertedAmount shouldBe 8.5
  }
}
