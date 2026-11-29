package org.llm4s.vectorstore

import org.llm4s.vectorstore.SQLiteKeywordIndex.Tokenizer
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{ Files, Path }
import java.sql.DriverManager
import scala.util.Using

/** `SQLiteKeywordIndex`'s tokenizer: `Trigram` finds a word inside unsegmented text, and is fixed at creation (#3026). */
class SQLiteKeywordTokenizerSpec extends AnyFlatSpec with Matchers with EitherValues {

  private val docs = Seq(
    KeywordDocument("ja", "日本語のテキストを検索する"),
    KeywordDocument("zh", "我们正在测试中文全文搜索功能"),
    KeywordDocument("en", "Scala is a functional language for the JVM")
  )

  private given Using.Releasable[SQLiteKeywordIndex] = _.close()

  private def withDir[A](f: Path => A): A = {
    val deleted: Using.Releasable[Path] = dir =>
      Using.resource(Files.walk(dir)) { stream =>
        stream.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))
      }
    Using.resource(Files.createTempDirectory("llm4s-sqlite-tokenizer"))(f)(using deleted)
  }

  private def ids(index: KeywordIndex, query: String): Seq[String] = index.search(query, 10).value.map(_.id)

  "The Trigram tokenizer" should "find a word inside Chinese and Japanese text" in {
    Using.resource(SQLiteKeywordIndex.inMemory(tokenizer = Tokenizer.Trigram).value) { index =>
      index.indexBatch(docs).value
      ids(index, "日本語") shouldBe Seq("ja")
      ids(index, "中文全文") shouldBe Seq("zh")
      ids(index, "functional") shouldBe Seq("en")
      ids(index, "FUNCTION*") shouldBe Seq("en")
      index.searchWithHighlights("日本語", 10).value.flatMap(_.highlights).mkString should include("<b>")
    }
  }

  "The default Unicode61 tokenizer" should "not find a word inside unsegmented text, which is why Trigram exists" in {
    Using.resource(SQLiteKeywordIndex.inMemory().value) { index =>
      index.tokenizer shouldBe Tokenizer.Unicode61
      index.indexBatch(docs).value
      ids(index, "日本語") shouldBe empty
      ids(index, "functional") shouldBe Seq("en")
    }
  }

  "A file-backed index" should "reopen with the tokenizer it was created with" in withDir { dir =>
    val path = dir.resolve("kw.db").toString
    Using.resource(SQLiteKeywordIndex(path, tokenizer = Tokenizer.Trigram).value)(_.indexBatch(docs).value)
    Using.resource(SQLiteKeywordIndex(SQLiteKeywordIndex.Config.file(path).withTokenizer(Tokenizer.Trigram)).value) {
      index => ids(index, "日本語") shouldBe Seq("ja")
    }
  }

  it should "refuse to open with another tokenizer than it was created with, either way round" in withDir { dir =>
    val trigram = dir.resolve("trigram.db").toString
    Using.resource(SQLiteKeywordIndex(trigram, tokenizer = Tokenizer.Trigram).value)(_ => ())
    val wrong = SQLiteKeywordIndex(trigram).left.value.message
    wrong should include("trigram tokenizer")
    wrong should include("not unicode61")

    val plain = dir.resolve("plain.db").toString
    Using.resource(SQLiteKeywordIndex(plain).value)(_ => ())
    SQLiteKeywordIndex(plain, tokenizer = Tokenizer.Trigram).left.value.message should include(
      "unicode61 tokenizer, not trigram"
    )
    // the refused open released the file: it opens again with the right tokenizer
    Using.resource(SQLiteKeywordIndex(plain).value)(_.count().value shouldBe 0L)
  }

  it should "check the tokenizer of the table a differently cased name opens" in withDir { dir =>
    val path = dir.resolve("cased.db").toString
    Using.resource(SQLiteKeywordIndex(path, "documents").value)(_.indexBatch(docs).value)
    SQLiteKeywordIndex(path, "DOCUMENTS", Tokenizer.Trigram).left.value.message should include(
      "unicode61 tokenizer, not trigram"
    )
    Using.resource(SQLiteKeywordIndex(path, "Documents").value)(_.count().value shouldBe 3L)
  }

  it should "open an index made before the option, with no tokenize clause, as Unicode61" in withDir { dir =>
    val path = dir.resolve("legacy.db").toString
    Using.resource(DriverManager.getConnection(s"jdbc:sqlite:$path")) { conn =>
      Using.resource(conn.createStatement()) { stmt =>
        stmt.executeUpdate("CREATE TABLE documents (id TEXT PRIMARY KEY, content TEXT NOT NULL, metadata TEXT)")
        stmt.executeUpdate("CREATE VIRTUAL TABLE documents_fts USING fts5(id, content)")
      }
    }
    Using.resource(SQLiteKeywordIndex(path).value)(_.tokenizer shouldBe Tokenizer.Unicode61)
    SQLiteKeywordIndex(path, tokenizer = Tokenizer.Trigram).isLeft shouldBe true
  }

  "SQLiteKeywordIndex.tokenizerName" should "read the tokenize option however it is written" in {
    SQLiteKeywordIndex.tokenizerName("CREATE VIRTUAL TABLE f USING fts5(id, content)") shouldBe "unicode61"
    SQLiteKeywordIndex.tokenizerName("CREATE VIRTUAL TABLE f USING fts5(id, content, tokenize = 'trigram')") shouldBe
      "trigram"
    SQLiteKeywordIndex.tokenizerName("""CREATE VIRTUAL TABLE f USING fts5(a, TOKENIZE="porter unicode61")""") shouldBe
      "porter"
  }
}
