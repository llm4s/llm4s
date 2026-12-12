package org.llm4s.agent.graph

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class StorableTextSpec extends AnyFlatSpec with Matchers:

  // lone surrogates built from code units: some tokenizers reject a lone surrogate escape
  private val high  = 0xd83d.toChar.toString
  private val low   = 0xde00.toChar.toString
  private val emoji = high + low // U+1F600, a valid pair
  private val nul   = '\u0000'.toString

  private val goodThread = ThreadId("thread-1")
  private def claim      = ClaimRequest(RunId("run-1"), None, 1.minute, None)

  private def nulAt(i: Int)      = Some(s"holds a NUL character at index $i")
  private def unpairedAt(i: Int) = Some(s"holds an unpaired surrogate at index $i")

  "StorableText.problem" should "accept ASCII, an emoji and the empty string" in {
    StorableText.problem("thread-1") shouldBe None
    StorableText.problem(s"a${emoji}b") shouldBe None
    StorableText.problem(emoji + emoji) shouldBe None
    StorableText.problem("") shouldBe None
  }

  it should "report a NUL at its index" in {
    StorableText.problem(s"a${nul}b") shouldBe nulAt(1)
    StorableText.problem(nul) shouldBe nulAt(0)
  }

  it should "report a lone high surrogate at the end, or before a letter, at its index" in {
    StorableText.problem(s"ab$high") shouldBe unpairedAt(2)
    StorableText.problem(s"a${high}b") shouldBe unpairedAt(1)
    StorableText.problem(s"$emoji$high") shouldBe unpairedAt(2)
  }

  it should "report a lone low surrogate at its index" in {
    StorableText.problem(s"${low}ab") shouldBe unpairedAt(0)
    StorableText.problem(s"a$low$high") shouldBe unpairedAt(1)
  }

  it should "report only the first problem" in {
    StorableText.problem(s"a${high}c${nul}") shouldBe unpairedAt(1)
    StorableText.problem(s"a${nul}c$high") shouldBe nulAt(1)
  }

  "StorableText.refusal" should "be None when every field is storable" in {
    StorableText.refusal("first" -> "ok", "second" -> emoji) shouldBe None
    StorableText.refusal() shouldBe None
  }

  it should "name the first field that cannot be stored" in {
    val error = StorableText.refusal("fine" -> "ok", "first" -> s"x$nul", "second" -> low)
    error.map(_.field) shouldBe Some("first")
    error.map(_.message).getOrElse("") should include("first holds a NUL character at index 1")
    (error.map(_.message).getOrElse("") should not).include("second")
  }

  "StorableText.ofClaim" should "accept a claim whose ids are all storable" in {
    StorableText.ofClaim(goodThread, claim.withTenantId(TenantId("t")).withId(ClaimRequestId("c"))) shouldBe None
  }

  it should "name a bad tenant id and a bad claim request id" in {
    StorableText.ofClaim(goodThread, claim.withTenantId(TenantId(s"t$high"))).map(_.field) shouldBe Some("tenantId")
    StorableText.ofClaim(goodThread, claim.withId(ClaimRequestId(s"c$nul"))).map(_.field) shouldBe
      Some("claimRequestId")
    StorableText.ofClaim(goodThread, ClaimRequest(RunId(s"r$low"), None, 1.minute, None)).map(_.field) shouldBe
      Some("runId")
  }

  it should "check the thread, run, tenant and claim request ids in that order" in {
    val allBad  = ClaimRequest(RunId(s"r$nul"), Some(TenantId(s"t$nul")), 1.minute, Some(ClaimRequestId(s"c$nul")))
    val goodRun = ClaimRequest(RunId("r"), allBad.tenantId, 1.minute, allBad.id)
    StorableText.ofClaim(ThreadId(s"th$high"), allBad).map(_.field) shouldBe Some("threadId")
    StorableText.ofClaim(goodThread, allBad).map(_.field) shouldBe Some("runId")
    StorableText.ofClaim(goodThread, goodRun).map(_.field) shouldBe Some("tenantId")
    StorableText.ofClaim(goodThread, goodRun.withTenantId(None)).map(_.field) shouldBe Some("claimRequestId")
  }

  "StorableText.ofCommit" should "accept a bare commit on a good thread" in {
    StorableText.ofCommit(goodThread, Commit(FencingToken(1L))) shouldBe None
  }

  it should "name a metadata value holding a lone surrogate" in {
    val commit = Commit(FencingToken(1L)).withMetadata(ThreadMetadata("owner" -> s"ada$high"))
    val error  = StorableText.ofCommit(goodThread, commit)
    error.map(_.field) shouldBe Some("metadataValue")
    error.map(_.message).getOrElse("") should include("unpaired surrogate at index 3")
  }

  it should "check the thread id first" in {
    val commit = Commit(FencingToken(1L)).withMetadata(ThreadMetadata("owner" -> s"ada$high"))
    StorableText.ofCommit(ThreadId(s"t$nul"), commit).map(_.field) shouldBe Some("threadId")
  }
