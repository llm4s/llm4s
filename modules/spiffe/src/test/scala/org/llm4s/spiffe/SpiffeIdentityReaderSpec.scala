package org.llm4s.spiffe

import org.llm4s.llmconnect.auth.SocketIdentityReader
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.util.ServiceLoader
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class SpiffeIdentityReaderSpec extends AnyFlatSpec with Matchers:

  private val socket = Some("unix:///run/spire/agent.sock")

  "SpiffeIdentityReader" should "return the fetched token" in {
    SpiffeIdentityReader.bounded(socket, "aud", 5.seconds)("jwt").map(_.reveal) shouldBe Right("jwt")
  }

  it should "give up on a silent agent" in {
    val result = SpiffeIdentityReader.bounded(socket, "aud", 100.millis) {
      Thread.sleep(60000)
      "late"
    }
    result.left.map(_.message).left.getOrElse("") should include("no answer within")
  }

  it should "name the socket and audience when the fetch fails" in {
    val message = SpiffeIdentityReader
      .bounded(socket, "aud", 5.seconds)(throw new IllegalStateException("secret detail"))
      .left
      .map(_.message)
      .left
      .getOrElse("")
    message should include("audience aud from unix:///run/spire/agent.sock")
    (message should not).include("secret detail")
  }

  it should "be found by ServiceLoader" in {
    ServiceLoader.load(classOf[SocketIdentityReader]).asScala.map(_.getClass) should contain(
      classOf[SpiffeIdentityReader]
    )
  }
