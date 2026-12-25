package org.llm4s.context

import org.llm4s.annotation.Experimental
import java.util.Locale
import org.llm4s.llmconnect.model._
import org.llm4s.types.Result
import org.llm4s.util.CodePointBoundary
import org.slf4j.LoggerFactory

/**
 * Implements rule-based deterministic compression for conversation context.
 *
 * This compressor applies predictable, reproducible transformations to reduce
 * token usage while preserving semantic meaning. Unlike LLM-based compression,
 * the output is deterministic and doesn't require API calls.
 *
 * ==Compression Pipeline==
 *
 * Compression occurs in two phases:
 *
 * 1. '''Tool Compaction''' (always applied):
 *    - Compresses large JSON/YAML tool outputs
 *    - Externalizes large and binary content, when an [[ArtifactStore]] is given
 *    - Truncates verbose logs and error traces
 *
 * 2. '''Subjective Edits''' (optional, requires `enableSubjectiveEdits`):
 *    - Removes filler words from transcript-like content
 *    - Deduplicates repetitive sentences
 *    - Truncates overly verbose assistant responses
 *
 * ==Safety Guarantees==
 *
 * The compressor is designed to be '''safe''' and '''conservative''':
 *  - User messages are '''never''' modified, by any rule this compressor applies
 *  - Nothing is externalized without an [[ArtifactStore]]: a pointer to content nobody kept could not be resolved
 *  - Code blocks and JSON are preserved verbatim
 *  - Filler word removal only applies to "transcript-like" content
 *  - Truncation preserves first and last sentences
 *
 * @example
 * {{{
 * val compressed = DeterministicCompressor.compressToCap(
 *   messages = conversation.messages,
 *   tokenCounter = counter,
 *   capTokens = 4000,
 *   enableSubjectiveEdits = true
 * )
 * }}}
 *
 * @see [[ToolOutputCompressor]] for the tool compaction implementation
 * @see [[CompressionRule]] for individual compression rules
 */
@Experimental
object DeterministicCompressor {
  private val logger = LoggerFactory.getLogger(getClass)

  /**
   * Compress messages to fit within a token budget.
   *
   * Applies tool compaction first, then optionally subjective edits until
   * the total token count is at or below `capTokens`.
   *
   * @param messages The messages to compress
   * @param tokenCounter Token counter for measuring compression progress
   * @param capTokens Target maximum token count
   * @param artifactStore Store for externalized content. With `None` nothing is externalized: oversized tool output
   *                      is compressed inline and binary content is left as it is
   * @param enableSubjectiveEdits Whether to apply filler word removal and truncation
   * @return Compressed messages, or an error if compression fails
   */
  def compressToCap(
    messages: Seq[Message],
    tokenCounter: ConversationTokenCounter,
    capTokens: Int,
    artifactStore: Option[ArtifactStore] = None,
    enableSubjectiveEdits: Boolean = false
  ): Result[Seq[Message]] = {
    val start = countTokens(messages, tokenCounter)
    logger.debug(s"Starting compression to cap=$capTokens (start=$start)")

    for {
      afterTool       <- toolCompaction(messages, artifactStore)
      afterSubjective <- subjectivePassIfNeeded(afterTool, tokenCounter, capTokens, enableSubjectiveEdits)
    } yield {
      val end = countTokens(afterSubjective, tokenCounter)
      logger.info(s"Compression complete: $start → $end tokens")
      afterSubjective
    }
  }

  /** Step 1: single tool-output compaction pass (schema/log/binary aware). */
  private def toolCompaction(
    messages: Seq[Message],
    store: Option[ArtifactStore]
  ): Result[Seq[Message]] =
    ToolOutputCompressor
      .compress(messages, store)
      .map { out =>
        logger.debug("Tool compaction done")
        out
      }

  /**
   * Step 2 (optional): run subjective rules until we’re ≤ cap.
   * Skips if subjective edits are disabled or we’re already within the cap.
   */
  private def subjectivePassIfNeeded(
    messages: Seq[Message],
    tokenCounter: ConversationTokenCounter,
    capTokens: Int,
    enableSubjectiveEdits: Boolean
  ): Result[Seq[Message]] = {
    val tokens = countTokens(messages, tokenCounter)
    if (!enableSubjectiveEdits || tokens <= capTokens) Right(messages)
    else applySubjectiveRulesToCap(messages, tokenCounter, capTokens)
  }

  /** Apply only the subjective rules (no tool rule) until we meet the cap. */
  private def applySubjectiveRulesToCap(
    messages: Seq[Message],
    tokenCounter: ConversationTokenCounter,
    capTokens: Int
  ): Result[Seq[Message]] = {
    @scala.annotation.tailrec
    def loop(rules: Seq[CompressionRule], curr: Seq[Message], currTokens: Int): Seq[Message] =
      if (currTokens <= capTokens || rules.isEmpty) curr
      else {
        val rule       = rules.head
        val next       = rule.transform(curr)
        val nextTokens = countTokens(next, tokenCounter)
        val (advance, tokens) =
          if (nextTokens < currTokens) (next, nextTokens) else (curr, currTokens)
        loop(rules.tail, advance, tokens)
      }

    val subjectiveRules = Seq(
      CompressionRule.removeFillerWords,
      CompressionRule.compressRepetitiveContent,
      CompressionRule.truncateVerboseResponses
      // If you want, you can also include:
      // CompressionRule.removeRedundantPhrases,
      // CompressionRule.consolidateExamples
    )

    val startTokens = countTokens(messages, tokenCounter)
    val out         = loop(subjectiveRules, messages, startTokens)
    Right(out)
  }

  /** Small helper for consistent token counting on sequences. */
  private def countTokens(messages: Seq[Message], counter: ConversationTokenCounter): Int =
    messages.map(counter.countMessage).sum
}

/**
 * Represents a named compression rule that transforms a sequence of messages.
 *
 * Rules are applied sequentially by [[DeterministicCompressor]] until the
 * token budget is met. Each rule is designed to be:
 *  - '''Idempotent''': Applying twice produces the same result
 *  - '''Safe''': Never removes critical semantic information
 *  - '''Measurable''': Token reduction can be calculated
 *
 * @param name Identifier for logging and debugging
 * @param transform The transformation function
 */
@Experimental
final case class CompressionRule private (name: String, transform: Seq[Message] => Seq[Message]) {

  /** Sets the rule's identifier. */
  def withName(name: String): CompressionRule = copy(name = name)

  /** Sets the transformation function. */
  def withTransform(transform: Seq[Message] => Seq[Message]): CompressionRule = copy(transform = transform)
}

/**
 * Built-in compression rules for common scenarios.
 *
 * ==Available Rules==
 *
 * The text rules leave user messages alone: they rewrite assistant text only.
 *
 *  - '''removeRedundantPhrases''': Removes "as I mentioned before", "like I said"
 *  - '''compressRepetitiveContent''': Deduplicates repeated sentences with "×N" markers, keeping the line breaks
 *    between the others; text with a code block or JSON in it is left alone
 *  - '''truncateVerboseResponses''': Summarizes very long assistant responses
 *  - '''removeFillerWords''': Cleans "um", "well", "you know" from transcripts
 *  - '''consolidateExamples''': Merges runs of example messages of one type (user, or assistant without tool calls)
 *  - '''compressToolOutputs''': Compresses large tool outputs (see [[ToolOutputCompressor]])
 */
@Experimental
object CompressionRule {

  /**
   * Creates a [[CompressionRule]].
   *
   * @param name Identifier for logging and debugging
   * @param transform The transformation function
   */
  def apply(name: String, transform: Seq[Message] => Seq[Message]): CompressionRule =
    new CompressionRule(name, transform)

  /** Removes phrases like "as I mentioned before", "like I said", etc. */
  val removeRedundantPhrases: CompressionRule = CompressionRule(
    "remove_redundant_phrases",
    messages => messages.map(compressRedundantPhrases)
  )

  val compressRepetitiveContent: CompressionRule = CompressionRule(
    "compress_repetitive_content",
    messages => messages.map(compressRepetitiveText)
  )

  val truncateVerboseResponses: CompressionRule = CompressionRule(
    "truncate_verbose_responses",
    messages => messages.map(truncateIfTooLong)
  )

  val removeFillerWords: CompressionRule = CompressionRule(
    "remove_filler_words",
    messages => messages.map(removeFillerWords)
  )

  val consolidateExamples: CompressionRule = CompressionRule(
    "consolidate_examples",
    messages => consolidateSimilarExamples(messages)
  )

  def compressToolOutputs(artifactStore: ArtifactStore): CompressionRule = CompressionRule(
    "compress_tool_outputs",
    messages => ToolOutputCompressor.compressToolOutputs(messages, artifactStore).getOrElse(messages)
  )

  private def compressRedundantPhrases(message: Message): Message =
    message match {
      case msg: AssistantMessage => msg.withContent(cleanupRedundancy(msg.content))
      case other                 => other
    }

  private def compressRepetitiveText(message: Message): Message =
    message match {
      case msg: AssistantMessage => msg.withContent(reduceRepetition(msg.content))
      case other                 => other
    }

  private def truncateIfTooLong(message: Message): Message = {
    val MaxTokens = 400 // Target token cap for verbose responses
    val MinTokens = 300 // Minimum tokens to preserve

    message match {
      case msg: AssistantMessage =>
        // Never truncate final answers or short messages, only intermediate verbose responses
        truncateAssistantMessage(msg, MaxTokens, MinTokens)
      case _ =>
        // Never truncate user input, system messages, or tool messages
        message
    }
  }

  private def truncateAssistantMessage(
    message: AssistantMessage,
    maxTokens: Int,
    minTokens: Int
  ): AssistantMessage = {
    val content         = message.content
    val estimatedTokens = estimateTokenCount(content)
    if (estimatedTokens <= maxTokens || estimatedTokens < minTokens * 2) message
    else {
      val summarized = summarizeContent(content, maxTokens)
      message.withContent(summarized)
    }
  }

  /**
   * Brings `content` within `targetTokens`, as `truncateAtWordBoundary` counts them. Up to three sentences are cut at a
   * word boundary. Longer content keeps its first and last sentences around a marker, and that summary is cut too when
   * it is still over the cap (#4076).
   */
  private def summarizeContent(content: String, targetTokens: Int): String = {
    val sentences = content.split("\\.\\s+").filter(_.trim.nonEmpty)
    sentences.length match {
      case n if n <= 3 => truncateAtWordBoundary(content, targetTokens)
      case n =>
        val firstSentence = sentences.head
        // The split leaves the content's own final full stop on the last sentence.
        val lastSentence = if (sentences.last.endsWith(".")) sentences.last else s"${sentences.last}."
        val middleCount  = n - 2
        truncateAtWordBoundary(s"$firstSentence. ...[summarized $middleCount sentences]... $lastSentence", targetTokens)
    }
  }

  private def truncateAtWordBoundary(content: String, targetTokens: Int): String = {
    val approxCharsPerToken = 4
    val targetChars         = targetTokens * approxCharsPerToken
    if (content.length <= targetChars) content
    else {
      // Never ends inside a surrogate pair, so the model is not sent half an emoji (#4076).
      val truncated = CodePointBoundary.take(content, targetChars)
      val lastSpace = truncated.lastIndexOf(' ')
      val finalCut  = if (lastSpace > targetChars * 0.8) truncated.take(lastSpace) else truncated
      s"$finalCut...[content capped for length]"
    }
  }

  private def estimateTokenCount(content: String): Int =
    (content.length / 3.5).toInt // ~1 token ≈ 3.5–4 chars

  private def removeFillerWords(message: Message): Message = {
    val fillerWords = Set("um", "uh", "well", "you know", "like", "actually", "basically")
    message match {
      case msg: UserMessage                                       => msg // never modify user input
      case msg: AssistantMessage if isPreciseContent(msg.content) => msg
      case msg: AssistantMessage if isTranscriptLike(msg.content) =>
        val cleaned = cleanFillerWords(msg.content, fillerWords)
        msg.withContent(cleaned)
      case other => other
    }
  }

  private def isPreciseContent(content: String): Boolean = {
    val lc = content.toLowerCase(Locale.ROOT)
    detectContentStructure(content, lc) match {
      case ContentStructure.Code | ContentStructure.Json | ContentStructure.Quoted | ContentStructure.Error |
          ContentStructure.Config =>
        true
      case ContentStructure.Text => false
    }
  }

  private def detectContentStructure(content: String, lc: String): ContentStructure =
    lc match {
      case c if c.contains("```")                                                             => ContentStructure.Code
      case _ if content.contains("{") && content.contains("}") && content.count(_ == '{') > 2 => ContentStructure.Json
      case _ if content.contains("\"") && content.count(_ == '"') > 4                         => ContentStructure.Quoted
      case c if c.contains("error:") || c.contains("exception")                               => ContentStructure.Error
      case _ if content.contains("=") && content.contains(":")                                => ContentStructure.Config
      case _                                                                                  => ContentStructure.Text
    }

  sealed private trait ContentStructure
  private object ContentStructure {
    case object Code   extends ContentStructure
    case object Json   extends ContentStructure
    case object Quoted extends ContentStructure
    case object Error  extends ContentStructure
    case object Config extends ContentStructure
    case object Text   extends ContentStructure
  }

  private def isTranscriptLike(content: String): Boolean = {
    val lc = content.toLowerCase(Locale.ROOT)
    TranscriptFillers.count(_.findFirstIn(lc).isDefined) >= 2 || TranscriptMarkers.exists(_.findFirstIn(lc).isDefined)
  }

  // A transcript is told by words that are only ever fillers, matched as whole words. As substrings "um" is in
  // "number" and "i mean" in "Hawaii means", and "well" and "like" are ordinary words ("works well", "tools like
  // this"): any of them made a plain reply read as a transcript, which then lost its "well"s, "like"s and line
  // breaks (#4110). The cleaner still removes "well" and "like" once a reply is a transcript.
  private val TranscriptFillers = Seq("um", "uh", "you know").map(phrase => wholePhrase(phrase).r)
  private val TranscriptMarkers = Seq("let me think", "so basically", "i mean").map(phrase => wholePhrase(phrase).r)

  /**
   * A pattern for `phrase` standing alone: no letter, combining mark, digit, `_` or `-` beside it, so a word with a
   * non-ASCII letter next to it ("éum", "uḿ") or a hyphenated compound ("well-known") is not it. Detection and the
   * cleaner both use it, so they agree on what a word is (`\b` is ASCII-only).
   */
  private def wholePhrase(phrase: String): String =
    "(?<![\\p{L}\\p{M}\\p{N}_-])" + java.util.regex.Pattern.quote(phrase) + "(?![\\p{L}\\p{M}\\p{N}_-])"

  /**
   * Merges each run of two or more consecutive example messages into one. A run holds messages of one type only:
   * all `UserMessage`s or all `AssistantMessage`s without tool calls. A message of another type ends the run, so a
   * question is never merged with its answer, nor a tool call with its result, and a `SystemMessage` or
   * `ToolMessage` is never merged at all.
   */
  private def consolidateSimilarExamples(messages: Seq[Message]): Seq[Message] = {
    def flush(accumulated: Seq[Message], run: Seq[Message]): Seq[Message] =
      if (run.length >= 2) accumulated :+ consolidateExampleBlock(run) else accumulated ++ run

    @scala.annotation.tailrec
    def groupExampleBlocks(
      remaining: Seq[Message],
      accumulated: Seq[Message],
      run: Seq[Message]
    ): Seq[Message] =
      remaining match {
        case Nil => flush(accumulated, run)
        case msg +: tail if isMergeableExample(msg) =>
          if (run.headOption.forall(_.getClass == msg.getClass)) groupExampleBlocks(tail, accumulated, run :+ msg)
          else groupExampleBlocks(tail, flush(accumulated, run), Seq(msg))
        case msg +: tail =>
          groupExampleBlocks(tail, flush(accumulated, run) :+ msg, Seq.empty)
      }

    groupExampleBlocks(messages, Seq.empty, Seq.empty)
  }

  /** An example message that may join a run: a user message, or an assistant message without tool calls. */
  private def isMergeableExample(message: Message): Boolean =
    containsExample(message) && !Message.hasMedia(Seq(message)) && // media is never consolidated away
      (message match {
        case _: UserMessage              => true
        case assistant: AssistantMessage => assistant.toolCalls.isEmpty
        case _                           => false
      })

  /** One message in place of a run of two or more of one type (see `consolidateSimilarExamples`). */
  private def consolidateExampleBlock(examples: Seq[Message]): Message = {
    val exampleContents = examples.map(_.content)
    val n               = exampleContents.length
    val first           = exampleContents.head
    val last            = exampleContents.last
    val consolidatedContent =
      if (n == 2)
        s"[Examples consolidated - 2 total]\n\nExample 1: $first\n\nExample 2: $last"
      else {
        val middleCount = n - 2
        s"[Examples consolidated - $n total]\n\nFirst: $first\n\n...[+ $middleCount additional examples]...\n\nLast: $last"
      }

    examples.head match {
      case assistant: AssistantMessage => assistant.withContent(consolidatedContent)
      case _                           => UserMessage(consolidatedContent) // a run is all user messages otherwise
    }
  }

  private def cleanupRedundancy(content: String): String =
    RedundantOpeners
      .foldLeft(content) { (text, opener) =>
        opener.replaceAllIn(
          text,
          m => scala.util.matching.Regex.quoteReplacement(Option(m.group(1)).fold("")(_.toUpperCase(Locale.ROOT)))
        )
      }
      .trim

  /**
   * A redundant phrase is dropped only as an aside that opens a sentence (the text's start, a line's start, or after
   * `.`, `!` or `?`) and is followed by a comma, and the sentence's next letter is capitalised. Anywhere else the words
   * carry meaning ("do not run it again", "try once more", "set it to repeat hourly") or belong to the sentence ("it
   * failed like I said it would"), so they stay (#4134).
   */
  private val RedundantOpeners = Seq(
    "as I mentioned before",
    "like I said",
    "to reiterate",
    "again",
    "as previously stated",
    "to repeat",
    "once more"
  ).map(phrase => ("(?im)(?:^|(?<=[.!?]\\s{1,16}))" + java.util.regex.Pattern.quote(phrase) + ",\\s*(\\p{L})?").r)

  private def reduceRepetition(content: String): String = {
    val sentences = sentencesOf(content)
    if (sentences.length <= 1 || holdsCodeOrJson(content)) content
    else {
      val kept = deduplicateWithCounts(sentences)
      if (kept.length == sentences.length) content
      else kept.map { case (sentence, end) => sentence + end }.mkString.stripTrailing
    }
  }

  private def holdsCodeOrJson(content: String): Boolean =
    detectContentStructure(content, content.toLowerCase(Locale.ROOT)) match {
      case ContentStructure.Code | ContentStructure.Json => true
      case _                                             => false
    }

  // The full stop after the number of a list item ("2. Check the disk") ends no sentence.
  private val SentenceEnd = "(?m)(?<!^[ \\t]{0,16}\\d{1,9})\\.\\s+".r

  /**
   * The sentences of `content`, each with its end as written: the full stop, if there is one, and the white space
   * after it.
   */
  private def sentencesOf(content: String): Vector[(String, String)] = {
    val ends = SentenceEnd.findAllMatchIn(content).toVector
    val from = ends.lastOption.fold(0)(_.end)
    val ended = (0 +: ends.map(_.end)).zip(ends).map { case (start, end) =>
      (content.substring(start, end.start), end.matched)
    }
    val last = content.substring(from)
    (ended :+ (last.stripSuffix(".") -> (if (last.endsWith(".")) "." else ""))).filter(_._1.trim.nonEmpty)
  }

  /**
   * Keeps the first occurrence of each sentence, in its original position, and
   * marks it with `[×N]` when the sentence occurs N > 1 times. Later copies are
   * dropped; every other sentence is kept where it is. A dropped copy that ended
   * a line or a paragraph still ends it.
   */
  private def deduplicateWithCounts(sentences: Seq[(String, String)]): Seq[(String, String)] = {
    val (_, kept, counts) =
      sentences.foldLeft((Map.empty[String, Int], Vector.empty[(String, String)], Vector.empty[Int])) {
        case ((firstIndex, kept, counts), (sentence, end)) =>
          val normalized = normalizeSentence(sentence)
          firstIndex.get(normalized) match {
            case None => (firstIndex + (normalized -> kept.length), kept :+ (sentence -> end), counts :+ 1)
            case Some(i) =>
              val (last, lastEnd) = kept.last
              val ended =
                if (end.count(_ == '\n') > lastEnd.count(_ == '\n')) kept.init :+ (last -> end) else kept
              (firstIndex, ended, counts.updated(i, counts(i) + 1))
          }
      }
    kept.zip(counts).map {
      case (sentence, 1)            => sentence
      case ((sentence, end), count) => (s"$sentence [×$count]", end)
    }
  }

  private def normalizeSentence(sentence: String): String =
    sentence
      .toLowerCase(Locale.ROOT)
      .replaceAll("\\s+", " ")
      .replaceAll("[.,;:!?]+$", "")
      .replaceAll("^[\\s\\-•]+", "")
      .trim

  private def cleanFillerWords(content: String, fillers: Set[String]): String =
    fillers
      .foldLeft(content)((text, filler) => s"(?i)${wholePhrase(filler)},?\\s*".r.replaceAllIn(text, ""))
      .replaceAll("\\s+", " ")
      .trim

  private def containsExample(message: Message): Boolean = {
    val lc = message.content.toLowerCase(Locale.ROOT)
    lc.contains("example") || lc.contains("for instance")
  }
}
