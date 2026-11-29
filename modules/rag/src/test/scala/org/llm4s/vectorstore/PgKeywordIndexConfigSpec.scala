package org.llm4s.vectorstore

import org.llm4s.security.Secret
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** `PgKeywordIndex.Config.fromJdbc` keeps the URL (#3374), and the languages the index takes (#3026). */
class PgKeywordIndexConfigSpec extends AnyFlatSpec with Matchers with EitherValues {

  private def fromJdbc(url: String) = PgKeywordIndex.Config.fromJdbc(url, "u", Secret("p"), "docs")

  "PgKeywordIndex.Config.fromJdbc" should "connect to every valid URL as it is, not fall back to localhost" in {
    Seq(
      "jdbc:postgresql://host1:5432,host2:5433/db?targetServerType=primary",
      "jdbc:postgresql://[::1]:5432/db",
      "jdbc:postgresql:///db",
      "jdbc:postgresql://db.example.com/db?sslmode=require",
      "jdbc:postgresql://db.example.com:6543/db"
    ).foreach { url =>
      val config = fromJdbc(url)
      config.jdbcUrl shouldBe url
      config.user shouldBe "u"
      config.tableName shouldBe "docs"
    }
  }

  it should "read host, port and database from a plain URL" in {
    val config = fromJdbc("jdbc:postgresql://db.example.com:6543/rag?sslmode=require")
    (config.host, config.port, config.database) shouldBe (("db.example.com", 6543, "rag"))
    val defaultPort = fromJdbc("jdbc:postgresql://db.example.com/rag")
    (defaultPort.host, defaultPort.port, defaultPort.database) shouldBe (("db.example.com", 5432, "rag"))
  }

  it should "not throw on a port too large for an Int" in {
    fromJdbc("jdbc:postgresql://h:99999999999/db").jdbcUrl shouldBe "jdbc:postgresql://h:99999999999/db"
  }

  "Config.withHost, withPort and withDatabase" should "connect to what they set, not the URL given" in {
    val config = fromJdbc("jdbc:postgresql://[::1]:5432/db")
    config.withHost("other").jdbcUrl shouldBe "jdbc:postgresql://other:5432/postgres"
    config.withPort(6000).jdbcUrl shouldBe "jdbc:postgresql://localhost:6000/postgres"
    config.withDatabase("x").jdbcUrl shouldBe "jdbc:postgresql://localhost:5432/x"
    PgKeywordIndex.Config().withJdbcUrl("jdbc:postgresql:///db").jdbcUrl shouldBe "jdbc:postgresql:///db"
    PgKeywordIndex.Config().jdbcUrl shouldBe "jdbc:postgresql://localhost:5432/postgres"
  }

  "PgKeywordIndex's language" should "be a built-in configuration, lower-cased" in {
    PgKeywordIndex.validateLanguage(" German ", "op").value shouldBe "german"
    PgKeywordIndex.validateLanguage("simple", "op").value shouldBe "simple"
  }

  it should "be a custom configuration's name, schema-qualified or not" in {
    PgKeywordIndex.validateLanguage("zhcfg", "op").value shouldBe "zhcfg"
    PgKeywordIndex.validateLanguage("search.Japanese_cfg", "op").value shouldBe "search.japanese_cfg"
    PgKeywordIndex.validateLanguage("c" * 63, "op").value shouldBe "c" * 63
  }

  it should "refuse anything that is not an identifier, so nothing raw reaches the SQL" in {
    Seq(
      "english'); DROP TABLE x; --",
      "eng lish",
      "a.b.c",
      "\"Quoted\"",
      "1english",
      "",
      "c" * 64,
      "schema."
    ).foreach(bad => withClue(bad)(PgKeywordIndex.validateLanguage(bad, "op").isLeft shouldBe true))
    PgKeywordIndex.validateLanguage(null, "op").isLeft shouldBe true
  }

  "PgKeywordIndex(config)" should "refuse an invalid language before connecting" in {
    PgKeywordIndex(PgKeywordIndex.Config(language = "x'y")).left.value.message should include("Invalid language")
  }
}
