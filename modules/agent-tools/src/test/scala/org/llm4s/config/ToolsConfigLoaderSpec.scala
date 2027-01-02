package org.llm4s.config

import org.scalatest.funsuite.AnyFunSuite
import pureconfig.ConfigSource
import com.typesafe.config.ConfigFactory
import org.llm4s.error.ConfigurationError
import org.llm4s.types.Result

import scala.concurrent.duration._

class ToolsConfigLoaderSpec extends AnyFunSuite {

  test("loadExaSearchTool loads valid configuration with different values") {
    val testCases = List(
      ("test-api-key-12345", "https://api.exa.ai", 10, "auto", 500),
      ("custom-key", "https://custom.exa.ai", 5, "neural", 1000)
    )

    testCases.foreach { case (apiKey, apiUrl, numResults, searchType, maxCharacters) =>
      val config = ConfigFactory.parseString(s"""
        llm4s.tools.exa {
          apiKey = "$apiKey"
          apiUrl = "$apiUrl"
          numResults = $numResults
          searchType = "$searchType"
          maxCharacters = $maxCharacters
        }
      """)

      val result = ToolsConfigLoader.loadExaSearchTool(ConfigSource.fromConfig(config))

      assert(result.isRight)
      result.foreach { exaConfig =>
        assert(exaConfig.apiKey.reveal == apiKey)
        assert(exaConfig.apiUrl == apiUrl)
        assert(exaConfig.numResults == numResults)
        assert(exaConfig.searchType == searchType)
        assert(exaConfig.maxCharacters == maxCharacters)
      }
    }
  }

  test("loadExaSearchTool accepts all valid searchType values") {
    val validTypes = List("auto", "neural", "fast", "deep")

    validTypes.foreach { searchType =>
      val config = ConfigFactory.parseString(s"""
        llm4s.tools.exa {
          apiKey = "test-key"
          apiUrl = "https://api.exa.ai"
          numResults = 10
          searchType = "$searchType"
          maxCharacters = 500
        }
      """)

      val result = ToolsConfigLoader.loadExaSearchTool(ConfigSource.fromConfig(config))

      assert(result.isRight, s"searchType '$searchType' should be valid")
      result.foreach(cfg => assert(cfg.searchType == searchType.toLowerCase))
    }
  }

  test("loadExaSearchTool rejects invalid searchType values") {
    val invalidTypes = List("invalid", "autoo", "neurall", "keyword", "semantic", "search", "")

    invalidTypes.foreach { searchType =>
      val config = ConfigFactory.parseString(s"""
        llm4s.tools.exa {
          apiKey = "test-key"
          apiUrl = "https://api.exa.ai"
          numResults = 10
          searchType = "$searchType"
          maxCharacters = 500
        }
      """)

      val result = ToolsConfigLoader.loadExaSearchTool(ConfigSource.fromConfig(config))

      assert(result.isLeft, s"searchType '$searchType' should be invalid")
      result.left.foreach(error =>
        assert(error.message.contains("searchType"), s"Error message should mention searchType: ${error.message}")
      )
    }
  }

  test("loadExaSearchTool accepts non-lowercase searchType values by normalizing them") {
    val mixedCaseTypes = List(
      ("AUTO", "auto"),
      ("NEURAL", "neural"),
      ("Neural", "neural"),
      ("Auto", "auto"),
      ("AuTo", "auto"),
      ("nEuRaL", "neural")
    )

    mixedCaseTypes.foreach { case (input, expected) =>
      val config = ConfigFactory.parseString(s"""
        llm4s.tools.exa {
          apiKey = "test-key"
          apiUrl = "https://api.exa.ai"
          numResults = 10
          searchType = "$input"
          maxCharacters = 500
        }
      """)

      val result = ToolsConfigLoader.loadExaSearchTool(ConfigSource.fromConfig(config))

      assert(result.isRight, s"searchType '$input' should be accepted and normalized")
      result.foreach(cfg => assert(cfg.searchType == expected, s"'$input' should be normalized to '$expected'"))
    }
  }

  test("loadExaSearchTool handles whitespace in searchType") {
    val testCases = List(
      ("  neural  ", "neural"),
      ("  auto", "auto"),
      ("fast  ", "fast"),
      (" deep ", "deep")
    )

    testCases.foreach { case (input, expected) =>
      val config = ConfigFactory.parseString(s"""
        llm4s.tools.exa {
          apiKey = "test-key"
          apiUrl = "https://api.exa.ai"
          numResults = 10
          searchType = "$input"
          maxCharacters = 500
        }
      """)

      val result = ToolsConfigLoader.loadExaSearchTool(ConfigSource.fromConfig(config))

      assert(result.isRight, s"searchType with whitespace should be valid")
      result.foreach(cfg => assert(cfg.searchType == expected, s"'$input' should be normalized to '$expected'"))
    }
  }

  test("loadExaSearchTool fails when required fields are missing") {
    val missingFieldConfigs = List(
      (
        """llm4s.tools.exa {
            apiUrl = "https://api.exa.ai"
            numResults = 10
            searchType = "auto"
            maxCharacters = 500
          }""",
        "apiKey"
      ),
      (
        """llm4s.tools.exa {
            apiKey = "test-key"
            numResults = 10
            searchType = "auto"
            maxCharacters = 500
          }""",
        "apiUrl"
      ),
      (
        """llm4s.tools.exa {
            apiKey = "test-key"
            apiUrl = "https://api.exa.ai"
            numResults = 10
            maxCharacters = 500
          }""",
        "searchType"
      )
    )

    missingFieldConfigs.foreach { case (configStr, fieldName) =>
      val config = ConfigFactory.parseString(configStr)
      val result = ToolsConfigLoader.loadExaSearchTool(ConfigSource.fromConfig(config))

      assert(result.isLeft, s"Should fail when $fieldName is missing")
    }
  }

  test("loadExaSearchTool fails when entire config section is missing or path is wrong") {
    val emptyConfig = ConfigFactory.empty()
    val resultEmpty = ToolsConfigLoader.loadExaSearchTool(ConfigSource.fromConfig(emptyConfig))
    assert(resultEmpty.isLeft)

    val wrongPathConfig = ConfigFactory.parseString("""
      llm4s.tools.wrong {
        apiKey = "test-key"
        apiUrl = "https://api.exa.ai"
        numResults = 10
        searchType = "auto"
        maxCharacters = 500
      }
    """)
    val resultWrong = ToolsConfigLoader.loadExaSearchTool(ConfigSource.fromConfig(wrongPathConfig))
    assert(resultWrong.isLeft)
  }

  test("loadExaSearchTool fails when field types are invalid") {
    val invalidTypeConfigs = List(
      (
        """llm4s.tools.exa {
            apiKey = "test-key"
            apiUrl = "https://api.exa.ai"
            numResults = "not-a-number"
            searchType = "auto"
            maxCharacters = 500
          }""",
        "numResults"
      ),
      (
        """llm4s.tools.exa {
            apiKey = "test-key"
            apiUrl = "https://api.exa.ai"
            numResults = 10
            searchType = "auto"
            maxCharacters = "five-hundred"
          }""",
        "maxCharacters"
      ),
      (
        """llm4s.tools.exa {
            apiKey = "test-key"
            apiUrl = "https://api.exa.ai"
            numResults = 10
            searchType = 123
            maxCharacters = 500
          }""",
        "searchType"
      )
    )

    invalidTypeConfigs.foreach { case (configStr, fieldName) =>
      val config = ConfigFactory.parseString(configStr)
      val result = ToolsConfigLoader.loadExaSearchTool(ConfigSource.fromConfig(config))

      assert(result.isLeft, s"Should fail when $fieldName has invalid type")
    }
  }

  private val brave =
    """apiKey = "k", apiUrl = "https://api.search.brave.com/res/v1", count = 5, safeSearch = "moderate""""
  private val duckDuckGo = """apiUrl = "https://api.duckduckgo.com/""""
  private val exa =
    """apiKey = "k", apiUrl = "https://api.exa.ai", numResults = 10, searchType = "auto", maxCharacters = 500"""

  private def source(tool: String, block: String, extra: String): ConfigSource =
    ConfigSource.fromConfig(ConfigFactory.parseString(s"llm4s.tools.$tool { $block\n$extra }"))

  private def braveTimeout(extra: String): Result[FiniteDuration] =
    ToolsConfigLoader.loadBraveSearchTool(source("brave", brave, extra)).map(_.timeout)
  private def duckDuckGoTimeout(extra: String): Result[FiniteDuration] =
    ToolsConfigLoader.loadDuckDuckGoSearchTool(source("duckduckgo", duckDuckGo, extra)).map(_.timeout)
  private def exaTimeout(extra: String): Result[FiniteDuration] =
    ToolsConfigLoader.loadExaSearchTool(source("exa", exa, extra)).map(_.timeout)

  private val timeouts = List("brave" -> braveTimeout, "duckduckgo" -> duckDuckGoTimeout, "exa" -> exaTimeout)

  private def refusesTimeout(result: Result[FiniteDuration], clue: String): Unit =
    result match {
      case Left(error: ConfigurationError) =>
        assert(error.missingKeys == List("timeout"), clue)
        assert(error.message.contains("timeout"), clue)
      case other => fail(s"$clue: expected a ConfigurationError, got $other")
    }

  test("each loader reads timeout, and takes 10 seconds when the key is absent") {
    timeouts.foreach { case (tool, load) =>
      assert(load("timeout = 30 seconds") == Right(30.seconds), tool)
      assert(load("") == Right(10.seconds), tool)
    }
  }

  test("each loader refuses a timeout that is not positive, naming the key") {
    timeouts.foreach { case (tool, load) =>
      refusesTimeout(load("timeout = 0 seconds"), s"$tool, zero")
      refusesTimeout(load("timeout = -1 seconds"), s"$tool, negative")
    }
  }

  test("loadExaSearchTool refuses a timeout outside 1 second to 5 minutes") {
    assert(exaTimeout("timeout = 1 second") == Right(1.second))
    assert(exaTimeout("timeout = 5 minutes") == Right(5.minutes))
    refusesTimeout(exaTimeout("timeout = 999 ms"), "too short")
    refusesTimeout(exaTimeout("timeout = 301 seconds"), "too long")
  }

  test("loadDuckDuckGoSearchTool reads maxResults and safeSearch, and takes their defaults when absent") {
    def load(extra: String) =
      ToolsConfigLoader
        .loadDuckDuckGoSearchTool(source("duckduckgo", duckDuckGo, extra))
        .map(c => (c.maxResults, c.safeSearch))

    assert(load("maxResults = 3, safeSearch = false") == Right((3, false)))
    assert(load("") == Right((10, true)))
  }

  test("loadDuckDuckGoSearchTool refuses a maxResults below 1, naming the key") {
    def load(maxResults: Int) =
      ToolsConfigLoader
        .loadDuckDuckGoSearchTool(source("duckduckgo", duckDuckGo, s"maxResults = $maxResults"))
        .map(_.maxResults)

    assert(load(1) == Right(1))
    List(0, -1).foreach { n =>
      load(n) match {
        case Left(error: ConfigurationError) =>
          assert(error.missingKeys == List("maxResults"), n)
          assert(error.message.contains("maxResults"), n)
        case other => fail(s"maxResults = $n: expected a ConfigurationError, got $other")
      }
    }
  }
}
