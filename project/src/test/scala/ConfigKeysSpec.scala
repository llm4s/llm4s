import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import sbt.IO

import java.io.File

/** Tests of `project/ConfigKeys.scala`, run with `sbt "reload plugins" test` (CI's quick checks). */
class ConfigKeysSpec extends AnyFlatSpec with Matchers {

  /** A scratch repository holding one module, `modules/m`, whose reference.conf is `conf`. */
  private def keysOf(conf: String, artifact: Option[String] = Some("llm4s-m")) =
    IO.withTemporaryDirectory { base =>
      IO.write(new File(base, "modules/m/src/main/resources/reference.conf"), conf)
      ConfigKeys.keys(base, Map("modules/m" -> artifact))
    }

  private def key(conf: String, path: String): ConfigKeys.Key =
    keysOf(conf).fold(es => fail(es.mkString("\n")), _.find(_.path == path).getOrElse(fail(s"no $path")))

  "keys" should "read a default, its type and the variable that overrides it" in {
    val k = key(
      """llm4s { tracing {
        |  # How long to wait. More text.
        |  timeout = 5 seconds
        |  timeout = ${?MY_TIMEOUT}
        |} }""".stripMargin,
      "llm4s.tracing.timeout"
    )
    k.tpe shouldBe "duration"
    k.default shouldBe Some("5 seconds")
    k.env shouldBe Seq("MY_TIMEOUT")
    k.meaning shouldBe "How long to wait."
    k.sources.map(_.artifact) shouldBe Seq(Some("llm4s-m"))
  }

  it should "list a key bound only to variables, every one in order, with no type or default" in {
    val k = key(
      """llm4s { process {
        |  # the search path
        |  path = ${?Path}
        |  path = ${?PATH}
        |} }""".stripMargin,
      "llm4s.process.path"
    )
    k.tpe shouldBe "-"
    k.default shouldBe None
    k.env shouldBe Seq("Path", "PATH")
    k.meaning shouldBe "The search path"
  }

  it should "list a key's variables in its own precedence, not in the order the file first names them" in {
    val conf =
      """llm4s { tracing {
        |  # Uses A first.
        |  first = ${?A}
        |  # Binds B, then A: A wins.
        |  second = ${?B}
        |  second = ${?A}
        |} }""".stripMargin
    key(conf, "llm4s.tracing.first").env shouldBe Seq("A")
    key(conf, "llm4s.tracing.second").env shouldBe Seq("B", "A")
  }

  it should "never show a secret's value" in {
    val names = Seq(
      "password",
      "apiKey",
      "secretKey",
      "privateKey",
      "accessKey",
      "passphrase",
      "clientSecret",
      "token",
      "credentials",
      "keyStorePassword"
    )
    names.foreach { name =>
      val conf = s"llm4s { rag {\n  # A credential.\n  $name = \"hunter2-literal\"\n} }"
      val k    = key(conf, s"llm4s.rag.$name")
      withClue(name)(k.default shouldBe None)
      IO.withTemporaryDirectory { base =>
        IO.write(new File(base, "modules/m/src/main/resources/reference.conf"), conf)
        val Right(ks) = ConfigKeys.keys(base, Map("modules/m" -> None)): @unchecked
        withClue(name)((ConfigKeys.page(base, ks) should not).include("hunter2-literal"))
      }
    }
  }

  it should "show the value of a key that only resembles a credential's name" in {
    Seq("keyStore", "trustStore", "publicKey", "maxTokens", "secretsFile").foreach { name =>
      withClue(name)(ConfigKeys.isSecret(name) shouldBe false)
    }
  }

  it should "ignore a variable in a commented-out example" in {
    keysOf("llm4s {\n  # Named.\n  providers {\n    # x { apiKey = ${?X_KEY} }\n  }\n}").map(_.map(_.path)) shouldBe
      Right(Seq("llm4s.providers"))
  }

  it should "take the comment of a block holding only that key, or of the key's own block" in {
    val conf =
      """llm4s {
        |  # Acme's shared API key.
        |  credentials { acme { apiKey = ${?ACME_API_KEY} } }
        |  agent {
        |    # The lease: its ttl and how often it is renewed.
        |    lease {
        |      ttl = 30 seconds
        |      renewEvery = 10 seconds
        |    }
        |  }
        |}""".stripMargin
    key(conf, "llm4s.credentials.acme.apiKey").meaning shouldBe "Acme's shared API key."
    key(conf, "llm4s.agent.lease.renewEvery").meaning shouldBe "The lease: its ttl and how often it is renewed."
  }

  it should "fail on a key with no comment, and on a key in no group" in {
    val Left(errors) = keysOf("llm4s {\n  agent { a = 1 }\n  # Unknown.\n  nowhere = 2\n}"): @unchecked
    errors.mkString("\n") should include("llm4s.agent.a (modules/m/src/main/resources/reference.conf) has no comment")
    errors.mkString("\n") should include("llm4s.nowhere")
    errors.mkString("\n") should include("is in no group")
  }

  it should "resolve a substitution of a dependency's key, and list only the keys the file declares" in {
    IO.withTemporaryDirectory { base =>
      IO.write(
        new File(base, "modules/core/src/main/resources/reference.conf"),
        "llm4s {\n  exchangeLogging {\n    # Whether to log.\n    enabled = false\n    enabled = ${?LOG_ON}\n  }\n}"
      )
      IO.write(
        new File(base, "modules/agent/src/main/resources/reference.conf"),
        "llm4s { agent {\n  # Follows core's flag.\n  logRuns = ${llm4s.exchangeLogging.enabled}\n} }"
      )
      val result = ConfigKeys.keys(
        base,
        Map("modules/core"  -> Some("llm4s-core"), "modules/agent" -> Some("llm4s-agent")),
        Map("modules/agent" -> Seq("modules/core"))
      )
      val Right(ks) = result: @unchecked
      ks.map(k => k.path -> k.sources.map(_.artifact)) shouldBe Seq(
        "llm4s.agent.logRuns"           -> Seq(Some("llm4s-agent")),
        "llm4s.exchangeLogging.enabled" -> Seq(Some("llm4s-core"))
      )
      val logRuns = ks.head
      logRuns.tpe shouldBe "boolean"
      logRuns.default shouldBe Some("false")
      logRuns.env shouldBe Seq("LOG_ON")
    }
  }

  it should "list no key for a module whose reference.conf has no llm4s block, though it depends on core" in {
    IO.withTemporaryDirectory { base =>
      IO.write(
        new File(base, "modules/core/src/main/resources/reference.conf"),
        "llm4s {\n  tracing {\n    # Where traces go.\n    mode = \"console\"\n  }\n}"
      )
      IO.write(
        new File(base, "modules/thirdparty/src/main/resources/reference.conf"),
        "akka { loglevel = \"INFO\" }"
      )
      val Right(ks) = ConfigKeys.keys(
        base,
        Map("modules/core"       -> Some("llm4s-core"), "modules/thirdparty" -> Some("llm4s-thirdparty")),
        Map("modules/thirdparty" -> Seq("modules/core"))
      ): @unchecked
      ks.map(k => k.path -> k.sources.map(_.artifact)) shouldBe Seq("llm4s.tracing.mode" -> Seq(Some("llm4s-core")))
    }
  }

  it should "end a key's meaning at a blank comment line, even when its first paragraph has no full stop" in {
    val conf =
      """llm4s { tracing {
        |  # Where traces go
        |  #
        |  # Second paragraph. More.
        |  mode = "console"
        |} }""".stripMargin
    key(conf, "llm4s.tracing.mode").meaning shouldBe "Where traces go"
  }

  "prose" should "escape HTML and table pipes outside code spans, and only pipes inside them" in {
    ConfigKeys.prose("It creates <name>_keyword & more") shouldBe "It creates &lt;name&gt;_keyword &amp; more"
    ConfigKeys.prose("a | b, `x <y> | z`") shouldBe "a \\| b, `x <y> \\| z`"
    ConfigKeys.prose("an odd ` backtick <b>") shouldBe "an odd ` backtick &lt;b&gt;"
  }

  "firstSentence" should "join a comment's lines and stop at its first sentence" in {
    ConfigKeys.firstSentence(Seq(" the model, e.g. gpt-5.", " Second one.")) shouldBe "The model, e.g. gpt-5."
    ConfigKeys.firstSentence(Seq(" Only a paragraph", "", " then another.")) shouldBe "Only a paragraph"
  }

  "page" should "record every source's hash and its own" in {
    IO.withTemporaryDirectory { base =>
      val conf = new File(base, "modules/m/src/main/resources/reference.conf")
      IO.write(conf, "llm4s { mcp {\n  # Servers.\n  servers {}\n} }")
      val Right(ks) = ConfigKeys.keys(base, Map("modules/m" -> None)): @unchecked
      val page      = ConfigKeys.page(base, ks)
      page should startWith("---\n")
      page should include(
        s"source modules/m/src/main/resources/reference.conf ${ConfigKeys.sha256(IO.readBytes(conf))}"
      )
      page should include("| `llm4s.mcp.servers` | object | `{}` | - | `modules/m` (unpublished) | Servers. |")
      val body = ConfigKeys.body(ks)
      page should include(s"page ${ConfigKeys.sha256(body.getBytes("UTF-8"))}")
    }
  }
}
