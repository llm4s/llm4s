package chat

import org.llm4s.toolapi.{ Schema, ToolBuilder, ToolRegistry }
import org.llm4s.types.Result

object Tools {

  private val schema = Schema
    .`object`[Map[String, Any]]("Word count request")
    .withProperty(Schema.property("text", Schema.string("The text to count the words of")))

  val registry: Result[ToolRegistry] =
    ToolBuilder[String]("count_words", "Counts the words in a text", schema)
      .withHandler { args =>
        args.getString("text").map(text => s"${text.split("\\s+").count(_.nonEmpty)} words")
      }
      .build()
      .flatMap(tool => ToolRegistry.of(Seq(tool)))
}
