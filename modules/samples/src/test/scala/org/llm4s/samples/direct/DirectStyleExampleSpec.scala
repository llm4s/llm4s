package org.llm4s.samples.direct

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.ByteArrayOutputStream
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration.*
import scala.concurrent.{ Await, Future }

class DirectStyleExampleSpec extends AnyFlatSpec with Matchers {

  "DirectStyleExample" should "run to its last step" in {
    val out = new ByteArrayOutputStream()
    // On another thread with a limit, so a deadlocked sample fails this test instead of hanging the suite.
    Await.result(Future(Console.withOut(out)(DirectStyleExample.main(Array.empty))), 1.minute)

    val printed = out.toString("UTF-8")
    printed should include("Combined: Right(")
    printed should include("Race: Some(Right(answer from the spare provider))")
    printed should include("Retried: Right(answer after one retry)")
  }
}
