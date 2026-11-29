package org.llm4s.config

import org.llm4s.types.ProviderModelTypes.asKey
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import pureconfig.ConfigSource

import java.nio.charset.StandardCharsets
import java.nio.file.{ Files, Path }

/** `llm4s.jev.apiKeyFile` and a shared `llm4s.credentials.typesafe.apiKeyFile` are re-read when the file changes (#3107). */
class JevApiKeyFileSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def keyFile(content: String): Path = {
    val file = Files.createTempFile("jev-key", ".txt")
    file.toFile.deleteOnExit()
    Files.writeString(file, content, StandardCharsets.UTF_8)
  }

  private def quoted(path: Path): String = "\"" + path.toString.replace("\\", "\\\\") + "\""

  private def rewrite(file: Path, content: String): Unit = {
    Files.writeString(file, content, StandardCharsets.UTF_8)
    // A rewrite within the file system's timestamp granularity is told apart by its size.
    Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000))
    ()
  }

  "JevConfigLoader" should "give the config a provider that re-reads llm4s.jev.apiKeyFile" in {
    val file   = keyFile("tsk-jev-file-key-0001\n")
    val config = JevConfigLoader.load(ConfigSource.string(s"llm4s.jev.apiKeyFile = ${quoted(file)}")).value
    config.apiKey.reveal shouldBe "tsk-jev-file-key-0001"
    config.apiKeyProvider.map(_.current().value.asKey) shouldBe Some("tsk-jev-file-key-0001")
    rewrite(file, "tsk-jev-file-key-000002\n")
    config.currentApiKey().value.reveal shouldBe "tsk-jev-file-key-000002"
  }

  it should "do the same for the shared llm4s.credentials.typesafe.apiKeyFile, and send a plain apiKey as is" in {
    val file = keyFile("tsk-jev-shared-key-01")
    val config =
      JevConfigLoader.load(ConfigSource.string(s"llm4s.credentials.typesafe.apiKeyFile = ${quoted(file)}")).value
    config.apiKeyProvider should not be empty
    config.currentApiKey().value.reveal shouldBe "tsk-jev-shared-key-01"

    val plain = JevConfigLoader.load(ConfigSource.string("""llm4s.jev.apiKey = "tsk-jev-inline-key-01"""")).value
    plain.apiKeyProvider shouldBe None
    plain.currentApiKey().value.reveal shouldBe "tsk-jev-inline-key-01"
  }
}
