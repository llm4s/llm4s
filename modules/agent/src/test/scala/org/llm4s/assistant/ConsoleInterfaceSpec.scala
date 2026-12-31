package org.llm4s.assistant

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.llm4s.trace.AnsiColors
import cats.Show

/**
 * Tests for ConsoleInterface types (MessageType, ConsoleConfig)
 */
class ConsoleInterfaceSpec extends AnyFlatSpec with Matchers {

  // ============ MessageType ============

  "MessageType" should "have Info type" in {
    MessageType.Info shouldBe a[MessageType]
  }

  it should "have Success type" in {
    MessageType.Success shouldBe a[MessageType]
  }

  it should "have Warning type" in {
    MessageType.Warning shouldBe a[MessageType]
  }

  it should "have Error type" in {
    MessageType.Error shouldBe a[MessageType]
  }

  it should "have AssistantResponse type" in {
    MessageType.AssistantResponse shouldBe a[MessageType]
  }

  it should "have Show instance" in {
    import MessageType.showMessageType

    Show[MessageType].show(MessageType.Info) shouldBe "Info"
    Show[MessageType].show(MessageType.Success) shouldBe "Success"
    Show[MessageType].show(MessageType.Warning) shouldBe "Warning"
    Show[MessageType].show(MessageType.Error) shouldBe "Error"
    Show[MessageType].show(MessageType.AssistantResponse) shouldBe "Assistant"
  }

  // ============ ConsoleConfig ============

  "ConsoleConfig" should "have sensible defaults" in {
    val config = ConsoleConfig()

    config.promptSymbol shouldBe "User> "
    config.assistantSymbol shouldBe "Assistant> "
    config.colorScheme should not be empty
  }

  it should "have color scheme for all message types" in {
    val config = ConsoleConfig()

    config.colorScheme.get(MessageType.Info) shouldBe defined
    config.colorScheme.get(MessageType.Success) shouldBe defined
    config.colorScheme.get(MessageType.Warning) shouldBe defined
    config.colorScheme.get(MessageType.Error) shouldBe defined
    config.colorScheme.get(MessageType.AssistantResponse) shouldBe defined
  }

  it should "allow custom prompt symbols" in {
    val config = ConsoleConfig(
      promptSymbol = ">>> ",
      assistantSymbol = "AI: "
    )

    config.promptSymbol shouldBe ">>> "
    config.assistantSymbol shouldBe "AI: "
  }

  it should "allow custom color scheme" in {
    val infoStyle: String => String      = s => AnsiColors.colorize(s, AnsiColors.BLUE)
    val successStyle: String => String   = s => AnsiColors.colorize(s, AnsiColors.CYAN)
    val warningStyle: String => String   = s => AnsiColors.colorize(s, AnsiColors.MAGENTA)
    val errorStyle: String => String     = s => AnsiColors.colorize(s, AnsiColors.RED)
    val assistantStyle: String => String = s => AnsiColors.colorize(s, AnsiColors.GREEN)
    val customScheme: Map[MessageType, String => String] = Map(
      MessageType.Info              -> infoStyle,
      MessageType.Success           -> successStyle,
      MessageType.Warning           -> warningStyle,
      MessageType.Error             -> errorStyle,
      MessageType.AssistantResponse -> assistantStyle
    )
    val config = ConsoleConfig(colorScheme = customScheme)

    config.colorScheme shouldBe customScheme
  }

  it should "style default color scheme entries with ANSI colour codes and reset" in {
    val config = ConsoleConfig()
    val expected = Map(
      MessageType.Info              -> AnsiColors.BLUE,
      MessageType.Success           -> AnsiColors.GREEN,
      MessageType.Warning           -> AnsiColors.YELLOW,
      MessageType.Error             -> AnsiColors.RED,
      MessageType.AssistantResponse -> AnsiColors.MAGENTA
    )

    expected.foreach { case (msgType, color) =>
      val styled = config.colorScheme(msgType)("hello")
      styled shouldBe s"${color}hello${AnsiColors.RESET}"
      styled should startWith(color)
      styled should endWith(AnsiColors.RESET)
    }
  }

  it should "strip escape characters from styled text" in {
    val config = ConsoleConfig()
    val styles = ConsoleConfig.StyleConfig()
    val input  = "a\u001b[2Kb"

    config.colorScheme(MessageType.Error)(input) shouldBe s"${AnsiColors.RED}a[2Kb${AnsiColors.RESET}"
    styles.highlight(input) shouldBe s"${AnsiColors.BOLD}${AnsiColors.GREEN}a[2Kb${AnsiColors.RESET}"
    styles.title(input) shouldBe s"${AnsiColors.BOLD}${AnsiColors.CYAN}a[2Kb${AnsiColors.RESET}"
    styles.prompt(input) shouldBe s"${AnsiColors.CYAN}a[2Kb${AnsiColors.RESET}"
    styles.command(input) shouldBe s"${AnsiColors.YELLOW}a[2Kb${AnsiColors.RESET}"
    styles.bold(input) shouldBe s"${AnsiColors.BOLD}a[2Kb${AnsiColors.RESET}"
    config.colorScheme.values.foreach { style =>
      (style(input) should not).include("\u001b[2K")
      style(input) should include("a[2Kb")
    }
  }

  it should "strip U+009B (C1 CSI) from styled text" in {
    val config = ConsoleConfig()
    val styles = ConsoleConfig.StyleConfig()
    val input  = "a\u009b2Kb"

    config.colorScheme(MessageType.Error)(input) shouldBe s"${AnsiColors.RED}a2Kb${AnsiColors.RESET}"
    styles.highlight(input) shouldBe s"${AnsiColors.BOLD}${AnsiColors.GREEN}a2Kb${AnsiColors.RESET}"
    styles.title(input) shouldBe s"${AnsiColors.BOLD}${AnsiColors.CYAN}a2Kb${AnsiColors.RESET}"
    styles.prompt(input) shouldBe s"${AnsiColors.CYAN}a2Kb${AnsiColors.RESET}"
    styles.command(input) shouldBe s"${AnsiColors.YELLOW}a2Kb${AnsiColors.RESET}"
    styles.bold(input) shouldBe s"${AnsiColors.BOLD}a2Kb${AnsiColors.RESET}"
    config.colorScheme.values.foreach { style =>
      (style(input) should not).include("\u009b")
      style(input) should include("a2Kb")
    }
  }

  // ============ ConsoleConfig.StyleConfig ============

  "ConsoleConfig.StyleConfig" should "have sensible defaults" in {
    val styles = ConsoleConfig.StyleConfig()

    styles.prompt should not be null
    styles.highlight should not be null
    styles.title should not be null
    styles.command should not be null
    styles.bold should not be null
  }

  it should "style default StyleConfig entries with ANSI colour, bold, and reset" in {
    val styles = ConsoleConfig.StyleConfig()

    styles.prompt("hi") shouldBe s"${AnsiColors.CYAN}hi${AnsiColors.RESET}"
    styles.highlight("hi") shouldBe s"${AnsiColors.BOLD}${AnsiColors.GREEN}hi${AnsiColors.RESET}"
    styles.title("hi") shouldBe s"${AnsiColors.BOLD}${AnsiColors.CYAN}hi${AnsiColors.RESET}"
    styles.command("hi") shouldBe s"${AnsiColors.YELLOW}hi${AnsiColors.RESET}"
    styles.bold("hi") shouldBe s"${AnsiColors.BOLD}hi${AnsiColors.RESET}"
  }

  it should "allow custom styles" in {
    val promptStyle: String => String    = s => AnsiColors.colorize(s, AnsiColors.RED)
    val highlightStyle: String => String = s => AnsiColors.boldColor(s, AnsiColors.YELLOW)
    val titleStyle: String => String     = s => AnsiColors.colorize(s, AnsiColors.BLUE)
    val commandStyle: String => String   = s => AnsiColors.colorize(s, AnsiColors.GREEN)
    val boldStyle: String => String      = s => AnsiColors.colorize(s, AnsiColors.BOLD)
    val customStyles = ConsoleConfig.StyleConfig(
      prompt = promptStyle,
      highlight = highlightStyle,
      title = titleStyle,
      command = commandStyle,
      bold = boldStyle
    )

    customStyles.prompt shouldBe promptStyle
    customStyles.title shouldBe titleStyle
  }

  it should "be included in ConsoleConfig" in {
    val config = ConsoleConfig()

    config.styles should not be null
    config.styles.prompt should not be null
  }

  it should "allow custom styles in ConsoleConfig" in {
    val promptStyle: String => String = s => AnsiColors.colorize(s, AnsiColors.MAGENTA)
    val customStyles                  = ConsoleConfig.StyleConfig(prompt = promptStyle)
    val config                        = ConsoleConfig(styles = customStyles)

    config.styles.prompt shouldBe promptStyle
  }

  // ============ ShowInstances ============

  "ShowInstances.showAssistantError" should "format IO errors" in {
    import ShowInstances.showAssistantError
    import org.llm4s.error.AssistantError

    val error = AssistantError.IOError("Failed to read", "read", None)
    Show[AssistantError].show(error) shouldBe "IO Error: Failed to read"
  }

  it should "format EOF errors" in {
    import ShowInstances.showAssistantError
    import org.llm4s.error.AssistantError

    val error = AssistantError.EOFError("Unexpected EOF", "read")
    Show[AssistantError].show(error) shouldBe "EOF Error: Unexpected EOF"
  }

  it should "format Display errors" in {
    import ShowInstances.showAssistantError
    import org.llm4s.error.AssistantError

    val error = AssistantError.DisplayError("Display failed", "render", None)
    Show[AssistantError].show(error) shouldBe "Display Error: Display failed"
  }

  it should "format other errors using message" in {
    import ShowInstances.showAssistantError
    import org.llm4s.error.AssistantError
    import org.llm4s.types.SessionId

    val error = AssistantError.SessionError("Session problem", SessionId("test"), "save")
    Show[AssistantError].show(error) should include("Session problem")
  }

  "ShowInstances.showLLMError" should "format LLM errors" in {
    import ShowInstances.showLLMError
    import org.llm4s.error.SimpleError

    val error = SimpleError("Test error")

    Show[org.llm4s.error.LLMError].show(error) should include("Test error")
  }
}
