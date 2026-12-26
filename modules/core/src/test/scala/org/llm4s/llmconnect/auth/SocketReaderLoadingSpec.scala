package org.llm4s.llmconnect.auth

import org.llm4s.error.ConfigurationError
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URLClassLoader
import java.nio.file.Files
import scala.util.Using

class SocketReaderLoadingSpec extends AnyFlatSpec with Matchers with EitherValues:

  "A SPIFFE socket source" should "return a typed error when the registered reader cannot be loaded" in {
    val root     = Files.createTempDirectory("broken-reader")
    val services = Files.createDirectories(root.resolve("META-INF/services"))
    val entry    = Files.writeString(services.resolve(classOf[SocketIdentityReader].getName), "example.MissingReader")
    Using.resource(new URLClassLoader(Array(root.toUri.toURL), classOf[SocketIdentityReader].getClassLoader)) {
      loader =>
        val error = IdentityTokenProvider.fromSocket(SpiffeSocket("databricks"), loader).current().left.value
        error shouldBe a[ConfigurationError]
        error.message should include("ServiceConfigurationError")
    }
    Seq(entry, services, services.getParent, root).foreach(Files.delete)
  }

  "SpiffeSocket" should "take a plain socket and SPIFFE ID" in {
    val socket = SpiffeSocket("databricks").withSocket("unix:///a.sock").withSpiffeId("spiffe://example.org/app")
    socket shouldBe SpiffeSocket("databricks", Some("unix:///a.sock"), Some("spiffe://example.org/app"))
  }
