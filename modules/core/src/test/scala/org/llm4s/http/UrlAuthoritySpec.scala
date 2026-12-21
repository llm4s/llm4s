package org.llm4s.http

import org.llm4s.http.UrlAuthority.{ Parts, Split }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.net.URI

/**
 * [[UrlAuthority]] reads the host of a URL whose name has an underscore, which `java.net.URI` leaves in the
 * authority (#3632, #4200), and nothing else the URI refused.
 */
class UrlAuthoritySpec extends AnyFlatSpec with Matchers:

  private def of(url: String): Option[Parts] = UrlAuthority.of(new URI(url))

  "UrlAuthority.of" should "give what the URI itself gives for a host it accepts" in {
    of("http://docs-site:8000/guide") shouldBe Some(Parts("docs-site", 8000, None))
    of("https://alice:pw@example.com/x") shouldBe Some(Parts("example.com", -1, Some("alice:pw")))
    of("http://[::1]:8080/x") shouldBe Some(Parts("[::1]", 8080, None))
    of("http://127.0.0.1/x") shouldBe Some(Parts("127.0.0.1", -1, None))
  }

  it should "read the host, port and user info of a name with an underscore from the authority" in {
    // the URI gives none of the three for these
    val uri = new URI("http://alice:pw@docs_site:8000/guide")
    (uri.getHost, uri.getPort, uri.getUserInfo) shouldBe ((null, -1, null))

    of("http://alice:pw@docs_site:8000/guide") shouldBe Some(Parts("docs_site", 8000, Some("alice:pw")))
    of("http://docs_site:8000/guide") shouldBe Some(Parts("docs_site", 8000, None))
    of("https://docs_site/guide") shouldBe Some(Parts("docs_site", -1, None))
    of("http://docs_site:/guide") shouldBe Some(Parts("docs_site", -1, None))
    of("http://My_Svc.internal:8000/x") shouldBe Some(Parts("My_Svc.internal", 8000, None))
    of("http://_dmarc.example.com/x") shouldBe Some(Parts("_dmarc.example.com", -1, None))
  }

  it should "give no host for an authority that is malformed for another reason" in {
    Seq(
      "http://docs_site:8000:9/x", // two ports
      "http://docs_site:abc/x",    // a port that is not a number
      "http://docs_site:+80/x",
      "http://docs_site:99999999999/x", // a port no Int holds
      "http://a_b%2Fc:80/x",            // a percent escape in the name
      "http://-foo_bar:80/x",           // a name that starts with a hyphen
      "http://docs_site./x",            // a name that ends with a dot
      "http://site_1.5/x",              // a last label that starts with a digit: refused with or without `_`
      "http://a_b..c/x"                 // an empty label
    ).foreach(url => withClue(url)(of(url) shouldBe None))
  }

  it should "give no host for what the URI refused without an underscore in it, as before" in {
    Seq("http://10.0.0.256/x", "http://docs-site:abc/x", "http://a..b/x", "http:///nohost", "mailto:a_b@example.com")
      .foreach(url => withClue(url)(of(url) shouldBe None))
  }

  "UrlAuthority.split" should "split the authority of any plain host name, leaving the port as written" in {
    UrlAuthority.split(new URI("http://squid_proxy:abc")) shouldBe Some(Split("squid_proxy", Some("abc"), None))
    UrlAuthority.split(new URI("http://proxy.corp:abc")) shouldBe Some(Split("proxy.corp", Some("abc"), None))
    UrlAuthority.split(new URI("http://alice:pw@squid_proxy")) shouldBe Some(
      Split("squid_proxy", None, Some("alice:pw"))
    )
    UrlAuthority.split(new URI("http://host:3128:99")) shouldBe None
    UrlAuthority.split(new URI("http://a_b%2Fc:80")) shouldBe None
  }
