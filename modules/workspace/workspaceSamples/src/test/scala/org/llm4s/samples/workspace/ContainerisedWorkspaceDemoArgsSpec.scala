package org.llm4s.samples.workspace

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class ContainerisedWorkspaceDemoArgsSpec extends AnyFlatSpec with Matchers {

  private def parse(args: String*): Either[String, DemoSettings] =
    ContainerisedWorkspaceDemo.parseArgs(args.toList)

  "The demo's command line" should "default to the llm4s repository and port 8080" in {
    parse() shouldBe Right(DemoSettings())
  }

  it should "read every flag in the --name value form" in {
    parse(
      "--image",
      "llm4s/workspace-runner:1.2.3",
      "--tag",
      "1.2.3",
      "--repo",
      "me/runner",
      "--workspace",
      "/tmp/ws",
      "--port",
      "18080"
    ) shouldBe Right(
      DemoSettings(
        workspaceDir = Some("/tmp/ws"),
        image = Some("llm4s/workspace-runner:1.2.3"),
        tag = Some("1.2.3"),
        repo = "me/runner",
        port = 18080
      )
    )
  }

  it should "read every flag in the --name=value form" in {
    parse("--image=me/runner:1.2.3", "--tag=1.2.3", "--repo=me/runner", "--port=1", "--workspace=/tmp/ws") shouldBe
      Right(
        DemoSettings(
          workspaceDir = Some("/tmp/ws"),
          image = Some("me/runner:1.2.3"),
          tag = Some("1.2.3"),
          repo = "me/runner",
          port = 1
        )
      )
  }

  it should "read -h and --help, in either form, without needing a value" in {
    parse("-h").map(_.help) shouldBe Right(true)
    parse("--help").map(_.help) shouldBe Right(true)
  }

  it should "keep the last value when a flag is given twice" in {
    parse("--tag", "1", "--tag", "2").map(_.tag) shouldBe Right(Some("2"))
  }

  it should "refuse a port that is not a whole number in range, naming the flag" in {
    for (bad <- List("abc", "0", "-1", "70000", "8080.5", "")) {
      val message = parse("--port", bad).swap.getOrElse("")
      message should include("--port")
      message should include(s"'$bad'")
    }
    parse("--port=70000").swap.getOrElse("") should include("--port")
    parse("--port", "65535").map(_.port) shouldBe Right(65535)
  }

  it should "refuse an unknown argument, naming it" in {
    parse("--tga", "0.1.11").swap.getOrElse("") should include("--tga")
    parse("--tga=0.1.11").swap.getOrElse("") should include("--tga")
  }

  it should "refuse a flag whose value is missing" in {
    parse("--tag", "--repo", "x").swap.getOrElse("") should include("--tag")
    parse("--tag").swap.getOrElse("") should include("--tag")
  }
}
