package org.llm4s.llmconnect.auth

import org.llm4s.error.ConfigurationError
import org.llm4s.security.Secret
import org.scalatest.{ Assertion, EitherValues }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URLClassLoader
import java.nio.file.{ Files, Path }
import java.util.Comparator
import scala.util.Using
import scala.util.Using.Releasable

/** Answers with the settings it was given, so a test can see what reached it. */
final class EchoSocketReader extends SocketIdentityReader:
  override def provider(socket: Option[String], audience: String, spiffeId: Option[String]): IdentityTokenProvider =
    () => Right(Secret(s"$socket $audience $spiffeId"))

class SocketReaderLoadingSpec extends AnyFlatSpec with Matchers with EitherValues:

  private val deleteTree: Releasable[Path] = root =>
    Using.resource(Files.walk(root))(_.sorted(Comparator.reverseOrder[Path]()).forEach(path => Files.delete(path)))

  /** Runs `test` with a class loader that registers `reader` as the only `SocketIdentityReader`. */
  private def withRegistered(reader: String)(test: ClassLoader => Assertion): Assertion =
    Using.resource(Files.createTempDirectory("socket-reader")) { root =>
      val services = Files.createDirectories(root.resolve("META-INF/services"))
      Files.writeString(services.resolve(classOf[SocketIdentityReader].getName), reader)
      Using.resource(new URLClassLoader(Array(root.toUri.toURL), classOf[EchoSocketReader].getClassLoader))(test)
    }(deleteTree)

  "A SPIFFE socket source" should "pass its settings to the registered reader" in {
    withRegistered(classOf[EchoSocketReader].getName) { loader =>
      val settings = SpiffeSocket("databricks", Some("unix:///a.sock"), Some("spiffe://example.org/app"))
      IdentityTokenProvider.fromSocket(settings, loader).current().value.reveal shouldBe
        "Some(unix:///a.sock) databricks Some(spiffe://example.org/app)"
    }
  }

  it should "return a typed error when the registered reader cannot be loaded" in {
    withRegistered("example.MissingReader") { loader =>
      val error = IdentityTokenProvider.fromSocket(SpiffeSocket("databricks"), loader).current().left.value
      error shouldBe a[ConfigurationError]
      error.message should include("ServiceConfigurationError")
    }
  }

  it should "return a typed error when a dependency of the reader is missing" in {
    withRegistered("example.BrokenReader") { loader =>
      val missingDependency = new ClassLoader(loader):
        override def loadClass(name: String, resolve: Boolean): Class[?] =
          if name == "example.BrokenReader" then throw new NoClassDefFoundError("example/Missing")
          else super.loadClass(name, resolve)
      val error = IdentityTokenProvider.fromSocket(SpiffeSocket("databricks"), missingDependency).current().left.value
      error shouldBe a[ConfigurationError]
      error.message should include("NoClassDefFoundError")
    }
  }

  "SpiffeSocket" should "take a plain socket and SPIFFE ID" in {
    val socket = SpiffeSocket("databricks").withSocket("unix:///a.sock").withSpiffeId("spiffe://example.org/app")
    socket shouldBe SpiffeSocket("databricks", Some("unix:///a.sock"), Some("spiffe://example.org/app"))
  }
