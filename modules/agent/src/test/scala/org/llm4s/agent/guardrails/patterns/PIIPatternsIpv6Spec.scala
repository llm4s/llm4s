package org.llm4s.agent.guardrails.patterns

import org.llm4s.agent.guardrails.builtin.PIIMasker
import org.llm4s.agent.guardrails.patterns.PIIPatterns.PIIType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * `PIIType.IPAddress` finds IPv6 addresses as well as IPv4 ones (#4209): an address in full, compressed (`::`), with
 * an IPv4 tail, or with a zone index is one match, masked whole; text that only looks like one (times, ratios, MAC
 * addresses, `::` in code) is left alone.
 */
class PIIPatternsIpv6Spec extends AnyFlatSpec with Matchers {

  private def found(text: String): Seq[String] = PIIType.IPAddress.findAll(text).map(_.value)

  "PIIType.IPAddress" should "find an IPv6 address written in full" in {
    found("client 2001:0db8:85a3:0000:0000:8a2e:0370:7334 connected") shouldBe Seq(
      "2001:0db8:85a3:0000:0000:8a2e:0370:7334"
    )
    found("from 2001:db8:0:0:1:0:0:1.") shouldBe Seq("2001:db8:0:0:1:0:0:1")
  }

  it should "find compressed IPv6 addresses" in {
    found("request from 2001:db8::ff00:42:8329 at noon") shouldBe Seq("2001:db8::ff00:42:8329")
    found("loopback ::1 only") shouldBe Seq("::1")
    found("prefix 2001:db8:: is documentation") shouldBe Seq("2001:db8::")
    found("FE80::0202:B3FF:FE1E:8329") shouldBe Seq("FE80::0202:B3FF:FE1E:8329")
  }

  it should "find an address with an IPv4 tail or a zone index as one match" in {
    found("mapped ::ffff:192.168.1.10 here") shouldBe Seq("::ffff:192.168.1.10")
    found("nat64 64:ff9b::198.51.100.7") shouldBe Seq("64:ff9b::198.51.100.7")
    found("link fe80::1ff:fe23:4567:890a%eth0 up") shouldBe Seq("fe80::1ff:fe23:4567:890a%eth0")
  }

  it should "find an address in brackets, before a port, or ending a clause" in {
    found("http://[2001:db8::1]:8080/path") shouldBe Seq("2001:db8::1")
    found("from 2001:db8::7: connection refused") shouldBe Seq("2001:db8::7")
    found("2001:db8::1, 2001:db8::2 and 10.0.0.1") shouldBe Seq("2001:db8::1", "2001:db8::2", "10.0.0.1")
  }

  it should "still find IPv4 addresses as before" in {
    found("192.168.1.1") shouldBe Seq("192.168.1.1")
    found("9192.168.1.19") shouldBe empty
    found("256.1.1.1") shouldBe empty
  }

  it should "leave alone text that only looks like an IPv6 address" in {
    found("at 10:15:30 and 23:59") shouldBe empty
    found("a ratio of 3:1 or 16:9") shouldBe empty
    found("MAC 00:1a:2b:3c:4d:5e") shouldBe empty
    found("std::vector and x :: xs and Foo::Bar") shouldBe empty
    found("dead::beef and cafe::face") shouldBe empty
    found("1:2:3:4:5:6:7:8:9") shouldBe empty
    found("a::before { content: '' }") shouldBe empty
  }

  "PIIMasker with PIIType.all" should "mask an IPv6 address whole" in {
    val masker = PIIMasker(PIIType.all)
    masker.transform("Login from 2001:db8::ff00:42:8329 failed") shouldBe "Login from [REDACTED_IP] failed"
    masker.transform("peer ::ffff:192.168.1.10 dropped") shouldBe "peer [REDACTED_IP] dropped"
  }
}
