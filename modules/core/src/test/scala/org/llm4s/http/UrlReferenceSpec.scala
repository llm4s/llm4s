package org.llm4s.http

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI

/** [[UrlReference]] keeps the page of a reference without a path, which `URI.resolve` does not. */
class UrlReferenceSpec extends AnyFlatSpec with Matchers:

  private def at(base: String)(reference: String): String =
    UrlReference.resolve(new URI(base), reference).toString

  "UrlReference.resolve" should "keep the path of the base when the reference has none" in {
    val list = at("https://example.com/docs/list?page=1#top")
    list("?page=2") shouldBe "https://example.com/docs/list?page=2"
    list("?page=2#end") shouldBe "https://example.com/docs/list?page=2#end"
    list("?") shouldBe "https://example.com/docs/list?"
    list("#end") shouldBe "https://example.com/docs/list?page=1#end"
    list("") shouldBe "https://example.com/docs/list?page=1"
    at("https://example.com")("?page=2") shouldBe "https://example.com?page=2"
  }

  it should "give the results of RFC 3986, section 5.4.1" in {
    Seq(
      "g:h"     -> "g:h",
      "g"       -> "http://a/b/c/g",
      "./g"     -> "http://a/b/c/g",
      "g/"      -> "http://a/b/c/g/",
      "/g"      -> "http://a/g",
      "//g"     -> "http://g",
      "?y"      -> "http://a/b/c/d;p?y",
      "g?y"     -> "http://a/b/c/g?y",
      "#s"      -> "http://a/b/c/d;p?q#s",
      "g#s"     -> "http://a/b/c/g#s",
      "g?y#s"   -> "http://a/b/c/g?y#s",
      ";x"      -> "http://a/b/c/;x",
      "g;x"     -> "http://a/b/c/g;x",
      "g;x?y#s" -> "http://a/b/c/g;x?y#s",
      ""        -> "http://a/b/c/d;p?q",
      "."       -> "http://a/b/c/",
      "./"      -> "http://a/b/c/",
      ".."      -> "http://a/b/",
      "../"     -> "http://a/b/",
      "../g"    -> "http://a/b/g",
      "../.."   -> "http://a/",
      "../../"  -> "http://a/",
      "../../g" -> "http://a/g"
    ).foreach((reference, expected) =>
      withClue(s"'$reference': ")(at("http://a/b/c/d;p?q")(reference) shouldBe expected)
    )
  }

  it should "refuse a reference that is not a URI, as URI.resolve does" in {
    an[IllegalArgumentException] should be thrownBy at("https://example.com/")("http://bad host/")
  }
