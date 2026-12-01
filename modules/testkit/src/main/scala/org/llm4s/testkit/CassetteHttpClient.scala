package org.llm4s.testkit

import org.llm4s.annotation.Experimental
import org.llm4s.error.{ ConfigurationError, LLMError, ValidationError }
import org.llm4s.http.{ HttpBody, HttpFailures, HttpMethod, HttpRequest, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.syntax.toResult
import org.llm4s.types.Result
import org.llm4s.util.{ Redaction, StructuredRedaction }

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets.{ ISO_8859_1, UTF_8 }
import java.nio.file.{ AtomicMoveNotSupportedException, CopyOption, Files, Path, StandardCopyOption }
import java.util.Base64
import scala.util.{ Try, Using }

/**
 * How a [[CassetteHttpClient]] uses its cassette file.
 *
 *  - `Replay` answers every request from the cassette, and never builds or calls a live client.
 *  - `Record` starts the cassette over, sends every request through the live client and writes each exchange.
 *  - `RecordIfMissing` is `Record` when the cassette file does not exist and `Replay` when it does, so a run with
 *    the cassette checked in never reaches the network.
 *  - `RecordNew` replays every request the cassette holds and records, live, every one it does not, appending it to
 *    the file: it completes a cassette a run left partial (a live call that timed out or failed). A `401`, `403`,
 *    `429` or `5xx` answer is returned but not written, so the next run asks again. A recording whose response had a
 *    value masked (a token exchange's `access_token`) is not replayed: that request goes live, so the client holds a
 *    real token for the requests that follow, and the fresh exchange replaces the old one in the file. Unlike
 *    `RecordIfMissing`, a request the recording lacks reaches the network, so use it to record, not in CI.
 */
@Experimental
enum CassetteMode {
  case Replay, Record, RecordIfMissing, RecordNew
}

/**
 * An [[org.llm4s.http.Llm4sHttpClient]] that records a provider's HTTP exchanges to a cassette file and replays them
 * (#459), for testing code that calls a real provider client without a network or an API key.
 *
 * Pass it to the client as `LlmClientOptions.default.withHttpClient(cassette)`. It reaches every provider that sends
 * through `Llm4sHttpClient` (openai-compatible and its dialects, Gemini, Vertex AI, Ollama, Perplexity, watsonx); the
 * `openai`, `anthropic` and `bedrock` chat clients send through their vendors' SDKs and ignore it.
 *
 * '''The cassette''' is one JSON file: `"llm4sCassette": 1` and the `interactions` in the order they happened, each a
 * `request` (`method`, `url`, `headers`, `body`) and a `response` (`status`, `headers`, `body`, and `masked`: whether
 * recording masked a value of the body; optional, and read as unknown when absent). A body is
 * `{"json": ...}` (a JSON request body, keys sorted), `{"text": "..."}` or `{"base64": "..."}`, and absent when empty.
 * A response body is kept as received, as text or base64, so a streamed (SSE) reply replays byte for byte.
 *
 * '''What is masked before anything is written''' (to `[REDACTED]`):
 *
 *  - every value llm4s holds as a `Secret`, wherever it appears in the URL, the headers or a body (a body that is not
 *    UTF-8 included, read byte for byte);
 *  - the value of every request header except a few that carry no credential (`Accept`, `Accept-Encoding`,
 *    `Content-Type`, `User-Agent`, `anthropic-version`, `anthropic-beta`, `openai-beta`, `x-goog-api-client`): a custom
 *    header may carry a gateway's token under any name;
 *  - the value of a response header whose name is a credential (`Set-Cookie`, ...), and the userinfo
 *    (`user:password@`) of the URL;
 *  - the value of a query parameter whose name is a credential (`api_key`, `access_token`, ...) or is `key`;
 *  - in a JSON request or response body, the value under every credential-named key at any depth (`access_token`,
 *    `id_token`, `api_key`, `client_secret`, `password`, ...), tool-call arguments and tool schemas included, and that
 *    value wherever else the same body repeats it, the model's text included. This catches a token a token exchange
 *    returns before llm4s holds it as a `Secret`. A string that itself holds JSON (a tool call's arguments sent as a
 *    string, a JSON-mode answer, a prompt that is a JSON object) is masked the same way, seven levels down at most (a
 *    JSON string deeper than that is masked whole); a repeat of a value masked inside such a string is masked only
 *    within that string. The rest of a JSON body, prompts and answers included, is written as it was;
 *  - in a request body that is text but not JSON (a form-encoded token request), what llm4s's log redaction masks:
 *    credential-named fields and values that look like vendor keys. A response that is not JSON (an SSE stream, plain
 *    text) only has registered secrets removed: a streamed reply's tool-call arguments are not masked by key;
 *  - in a `Location` or `Content-Location` response header, the URL's credential query parameters and userinfo.
 *
 * A query parameter's name is checked percent-decoded (`access%5Ftoken`), and written as it was sent.
 *
 * A secret in free text that matches none of these (a key pasted into a prompt) is written. Read a new cassette before
 * committing it.
 *
 * '''Matching.''' On replay a request matches a recorded one with the same method, URL and body, each masked as above;
 * a JSON body is compared as JSON, and its prompts exactly, after that masking. A text body that is not JSON is
 * compared after its log redaction, so two such bodies that differ only in what that masks match. Headers are not
 * compared unless named in `matchHeaders` (`anthropic-beta`, ...), and credential headers never are, so a dummy key
 * replays a recording made with a real one. Each recorded interaction plays once per client, the first unplayed match
 * first. A request that matches none is a `Left(`[[CassetteMismatchError]]`)`, naming the first JSON path at which its
 * body differs from the recording, or the matched header that differs; in every mode but `RecordNew` it is never sent
 * anywhere.
 *
 * '''Sharing a file.''' Clients that record to one path in one JVM (`Record`, `RecordIfMissing` without the file,
 * `RecordNew`) share its interactions and write lock, so a target client and a judge client recording to one cassette
 * keep both their exchanges, and a later replay serves both. Open them all before either sends: opening one in
 * `Record` starts the shared cassette over.
 *
 * In `Record` mode a response body is read whole before it is returned, so a recording run does not stream in real
 * time. A body over [[CassetteHttpClient.MaxBodyBytes]], a multipart body, and an exchange that would make the cassette
 * larger than [[CassetteHttpClient.MaxCassetteBytes]] are refused with a `ValidationError`. A failure of the live
 * client is returned as it is and not recorded. The live client stays the caller's to close; close the cassette client
 * too (`Using.resource`), which releases its hold on a shared cassette.
 *
 * '''Known limitations.'''
 *
 *  - Replay returns what was written, masked: a value under a credential-named key (a tool-call argument named
 *    `token`, say a pagination token) replays as `[REDACTED]`, so a flow that sends that value back cannot replay.
 *  - A response that is not JSON (a form-encoded OAuth token response) and JSON nested deeper than llm4s's structural
 *    redaction reads are only scrubbed of registered secrets.
 *  - What is masked, and so what matches, depends on which secrets the JVM has registered (`Redaction.scrubKnown`): a
 *    request recorded in a JVM that held a secret may not match one replayed in a JVM that did not.
 *  - Embedding clients that take a supplied HTTP client (voyage, jina, cohere, openai embeddings) record and replay
 *    too; the `openai`, `anthropic` and `bedrock` chat clients ignore `options.httpClient`.
 */
@Experimental
final class CassetteHttpClient private (
  val path: Path,
  val mode: CassetteMode,
  live: () => Llm4sHttpClient,
  tape: CassetteHttpClient.Tape,
  held: Option[Path],
  matchedHeaders: Seq[String],
  maxBodyBytes: Int,
  maxCassetteBytes: Long
) extends Llm4sHttpClient {
  import CassetteHttpClient.*

  /** The interactions of `tape` this instance has played or recorded itself: each plays once per instance. */
  private var played: Set[Int] = Set.empty

  private val closed = new java.util.concurrent.atomic.AtomicBoolean(false)

  /**
   * Releases this client's hold on its cassette: once every client recording to a path is closed, the next client on
   * it reads the file afresh. It never closes the live client, which stays the caller's. Closing twice does nothing; a
   * closed client answers every request with a `Left`.
   */
  override def close(): Unit =
    if (closed.compareAndSet(false, true)) held.foreach(release)

  /** Whether this client holds a shared tape in the registry: a recording client does, a replaying one does not. */
  private[testkit] def holds: Boolean = held.isDefined

  /**
   * The recorded interactions no request has played yet, as `METHOD url`, in the cassette's order. Empty when every
   * recording was used; in `Record` mode, every interaction recorded so far. A cassette shared by several clients
   * (one path) lists what this client has not played, the others' recordings included.
   */
  def unplayed: Vector[String] = tape.synchronized {
    tape.interactions.indices.filterNot(played).map(i => tape.interactions(i).request.describe).toVector
  }

  override def send(request: HttpRequest): Result[StreamingHttpResponse] =
    for {
      _     <- Either.cond(!closed.get, (), ConfigurationError(s"the cassette client for $path is closed"))
      bytes <- requestBytes(request)
      sent = Sent(
        request.method,
        redactUrl(request.fullUrl),
        redactHeaders(request.headers, matchedHeaders),
        requestBody(bytes)
      )
      response <- mode match {
        case CassetteMode.Replay => replay(sent)
        case CassetteMode.Record => record(request, sent, keepFailures = true)
        case _ =>
          claim(sent)(playUnlessMasked) match {
            case Left(_)                => record(request, sent, keepFailures = false, replacing = None)
            case Right(Left(recording)) => record(request, sent, keepFailures = false, replacing = Some(recording))
            case Right(Right(response)) => Right(response)
          }
      }
    } yield response

  private def requestBytes(request: HttpRequest): Result[Array[Byte]] =
    request.body match {
      case HttpBody.Multipart(_) =>
        Left(
          ValidationError("cassette", s"a multipart body (${request.method.name}) cannot be recorded or replayed yet")
        )
      case body =>
        val bytes = body match {
          case HttpBody.Text(text)   => text.getBytes(UTF_8)
          case HttpBody.Bytes(value) => value
          case _                     => Array.emptyByteArray
        }
        withinLimit(bytes, s"the request body of ${request.method.name} ${redactUrl(request.fullUrl)}")
    }

  private def withinLimit(bytes: Array[Byte], what: => String): Result[Array[Byte]] =
    if (bytes.length > maxBodyBytes)
      Left(ValidationError("cassette", s"$what is over $maxBodyBytes bytes, the cassette's limit for one body"))
    else Right(bytes)

  private def replay(sent: Sent): Result[StreamingHttpResponse] = claim(sent)(play)

  /** The response of recording `i`, which counts as played. Called under the tape's lock. */
  private def play(i: Int): StreamingHttpResponse = {
    played += i
    val response = tape.interactions(i).response
    StreamingHttpResponse(response.status, new ByteArrayInputStream(response.body), response.headers.toMap)
  }

  /**
   * In `RecordNew`: [[play]] the recording `i`, unless its response had a value masked. Then its index, so the request
   * goes live, gets the real value (a token), and its exchange replaces that same recording. It counts as played only
   * once that refresh is written, so a refresh that is not (a timeout, a 401 or a 503) leaves it for the retry.
   */
  private def playUnlessMasked(i: Int): Either[Int, StreamingHttpResponse] =
    if (tape.interactions(i).response.wasMasked) Left(i) else Right(play(i))

  /**
   * `use` applied, under the tape's lock, to the first unplayed recording `sent` matches, so recordings are taken in
   * order; a [[CassetteMismatchError]] when none does.
   */
  private def claim[A](sent: Sent)(use: Int => A): Either[CassetteMismatchError, A] =
    tape.synchronized {
      val interactions = tape.interactions
      val sameRoute = interactions.indices.filter { i =>
        interactions(i).request.method == sent.method && interactions(i).request.url == sent.url
      }
      sameRoute.find(i => !played(i) && matches(interactions(i), sent)) match {
        case Some(i) => Right(use(i))
        case None =>
          Left(CassetteMismatchError(path.toString, sent.describe, mismatchReason(interactions, sent, sameRoute)))
      }
    }

  private def replaysAs(interaction: Interaction, sent: Sent): Boolean =
    interaction.request.method == sent.method && interaction.request.url == sent.url && matches(interaction, sent)

  private def matches(interaction: Interaction, sent: Sent): Boolean =
    interaction.request.body == sent.body && headerDifference(interaction.request, sent).isEmpty

  /** The first header of [[matchedHeaders]] whose value `sent` and `recorded` differ on, with the two values. */
  private def headerDifference(recorded: Sent, sent: Sent): Option[(String, String, String)] =
    matchedHeaders.iterator.map(name => (name, recorded.header(name), sent.header(name))).collectFirst {
      case (name, r, s) if r != s => (name, r.fold(Absent)(quoted), s.fold(Absent)(quoted))
    }

  private def mismatchReason(interactions: Vector[Interaction], sent: Sent, sameRoute: IndexedSeq[Int]): String = {
    val sameBody = sameRoute.filter(i => interactions(i).request.body == sent.body)
    if (sameRoute.isEmpty)
      s"no recorded request has this method and URL (the cassette holds ${counted(interactions.size, "interaction")})"
    else
      sameBody.find(i => !played(i)) match {
        case Some(i) =>
          headerDifference(interactions(i).request, sent).fold("")((name, was, is) =>
            s"the header $name differs from the recorded one: recorded $was, sent $is"
          )
        case None if sameBody.nonEmpty =>
          val (them, were) = if (sameBody.size == 1) ("interaction", "was") else ("interactions", "were")
          s"the ${sameBody.size} recorded $them with this request $were already played"
        case None =>
          val compared = sameRoute.find(i => !played(i)).getOrElse(sameRoute.head)
          bodyDifference(interactions(compared).request.body, sent.body)
      }
  }

  /**
   * Sends `request` through the live client and appends the exchange to the cassette. With `keepFailures` false (in
   * `RecordNew`), a `401`, `403`, `429` or `5xx` answer is returned but not written, so the next run asks again, and
   * the exchange replaces the recording at `replacing`, the one whose masked response sent it live, if any.
   */
  private def record(
    request: HttpRequest,
    sent: Sent,
    keepFailures: Boolean,
    replacing: Option[Int] = None
  ): Result[StreamingHttpResponse] =
    for {
      answered <- live().send(request)
      bytes    <- readBounded(request, sent, answered)
      written = redactResponseBody(bytes)
      response = Answer(
        answered.statusCode,
        redactResponseHeaders(answered.headers),
        written,
        Some(!java.util.Arrays.equals(written, bytes))
      )
      _ <-
        if (keepFailures || !isNotKept(answered.statusCode)) append(Interaction(sent, response), replacing)
        else Right(())
    } yield StreamingHttpResponse(answered.statusCode, new ByteArrayInputStream(bytes), answered.headers)

  /**
   * Appends `interaction` to the shared tape and writes it; this instance counts it as played. With `replacing`, it
   * takes the place of that recording instead, while the tape still holds there a request this one replays as (the
   * same method, URL and body, and matched headers; header-name case and unmatched headers aside).
   */
  private def append(interaction: Interaction, replacing: Option[Int]): Result[Unit] =
    tape.synchronized {
      val current    = tape.interactions
      val stale      = replacing.filter(i => current.lift(i).exists(replaysAs(_, interaction.request)))
      val (next, at) = stale.fold((current :+ interaction, current.size))(i => (current.updated(i, interaction), i))
      write(next).map { _ =>
        tape.interactions = next
        played += at
      }
    }

  private def readBounded(request: HttpRequest, sent: Sent, response: StreamingHttpResponse): Result[Array[Byte]] =
    HttpFailures
      .attempt(request.method.name, request.url, request.idleTimeout)(
        Using.resource(response.body)(_.readNBytes(maxBodyBytes + 1))
      )
      .flatMap(withinLimit(_, s"the response body of ${sent.describe}"))

  /** Writes the cassette holding `next`, unless it would be over the limit: then the file keeps what it had. */
  private[testkit] def write(next: Vector[Interaction]): Result[Unit] =
    writeCassette(path, next, maxCassetteBytes)
}

object CassetteHttpClient {

  /** The largest request or response body a cassette records: 8 MiB. */
  val MaxBodyBytes: Int = 8 * 1024 * 1024

  /** The largest cassette file read or written: 64 MiB. */
  val MaxCassetteBytes: Long = 64L * 1024 * 1024

  /**
   * A cassette at `path` used in `mode`. `live` is the client a recording sends through, built only when the mode
   * records: in `Replay`, in `RecordIfMissing` with the cassette present, and in `RecordNew` until a request is not in
   * the cassette, it is never evaluated. The live client stays the caller's to close: create it first and close it
   * when the test is done (`Using.resource(Llm4sHttpClient.create()) { live => ... }`).
   *
   * `Replay` fails when the file is missing, larger than [[MaxCassetteBytes]] or not a cassette; `Record` when the
   * file cannot be written (it writes an empty cassette at once, so a run that records nothing leaves no stale
   * recording). `RecordIfMissing` writes the file only with its first recorded exchange, so a first run whose live
   * calls all fail leaves no cassette behind, and the next run records again. `RecordNew` reads the file when it is
   * there, as `Replay` does, and starts empty when it is not.
   *
   * `matchHeaders` names request headers a replayed request must also match on (`anthropic-beta`,
   * `anthropic-version`), compared case-insensitively by name; by default none are. Their values are written to the
   * cassette (with registered secrets removed) so they can be compared. A credential header (`Authorization`,
   * `x-api-key`, a name holding `auth`, `key`, `token`, `secret` or `cookie`) is never compared and stays masked:
   * naming one is a `ValidationError`.
   *
   * Clients opened on one path (the same file, however the path is spelled) share one list of interactions and one
   * write lock, so a target client and a judge client recording to one cassette keep both their exchanges. Open them
   * all before either sends: opening in `Record` starts the shared cassette over. Close each when done: the shared list
   * is dropped once the last client on its path is closed, and the next client reads the file afresh.
   */
  def apply(
    path: Path,
    mode: CassetteMode,
    live: => Llm4sHttpClient,
    matchHeaders: Seq[String] = Seq.empty
  ): Result[CassetteHttpClient] =
    open(path, mode, live, MaxBodyBytes, MaxCassetteBytes, matchHeaders)

  /** The cassette at `path`, replayed: no live client is involved. `matchHeaders` is as for [[apply]]. */
  def replay(path: Path, matchHeaders: Seq[String] = Seq.empty): Result[CassetteHttpClient] =
    open(path, CassetteMode.Replay, NoLiveClient, MaxBodyBytes, MaxCassetteBytes, matchHeaders)

  /** [[apply]] with the limits given, for the specs. */
  private[testkit] def open(
    path: Path,
    mode: CassetteMode,
    live: => Llm4sHttpClient,
    maxBodyBytes: Int,
    maxCassetteBytes: Long,
    matchHeaders: Seq[String] = Seq.empty
  ): Result[CassetteHttpClient] = {
    lazy val client = live
    def made(as: CassetteMode, tape: Tape, headers: Seq[String], held: Option[Path] = None) =
      new CassetteHttpClient(path, as, () => client, tape, held, headers, maxBodyBytes, maxCassetteBytes)

    /** `use` with the shared tape of `path` held; the hold is released unless `use` returns a client that keeps it. */
    def holding(use: (Tape, Path) => Result[CassetteHttpClient]): Result[CassetteHttpClient] = {
      val key    = registryKey(path)
      val tape   = acquire(key)
      val opened = tape.synchronized(use(tape, key))
      if (!opened.exists(_.holds)) release(key)
      opened
    }
    matchedHeaderNames(matchHeaders).flatMap { headers =>
      mode match {
        case CassetteMode.Replay =>
          load(path, maxCassetteBytes).map(loaded => made(CassetteMode.Replay, new Tape(loaded), headers))
        case CassetteMode.Record =>
          holding { (tape, key) =>
            writeCassette(path, Vector.empty, maxCassetteBytes).map { _ =>
              tape.interactions = Vector.empty
              made(CassetteMode.Record, tape, headers, Some(key))
            }
          }
        case CassetteMode.RecordIfMissing =>
          holding { (tape, key) =>
            if (Files.exists(path))
              load(path, maxCassetteBytes).map(loaded => made(CassetteMode.Replay, new Tape(loaded), headers))
            else {
              tape.interactions = Vector.empty
              Right(made(CassetteMode.Record, tape, headers, Some(key)))
            }
          }
        case CassetteMode.RecordNew =>
          holding { (tape, key) =>
            val loaded = if (Files.exists(path)) load(path, maxCassetteBytes) else Right(Vector.empty)
            loaded.map { interactions =>
              tape.interactions = interactions
              made(CassetteMode.RecordNew, tape, headers, Some(key))
            }
          }
      }
    }
  }

  /** What [[replay]] passes as its live client: a replaying cassette never sends through it. */
  private[testkit] object NoLiveClient extends Llm4sHttpClient {
    override def send(request: HttpRequest): Result[StreamingHttpResponse] =
      Left(ConfigurationError("a replaying cassette has no live client"))
  }

  /**
   * The interactions of one cassette file, shared by every recording client opened on it, and the lock their writes
   * take (the tape itself). After every successful write it holds what the file holds.
   */
  final private[testkit] class Tape(@volatile var interactions: Vector[Interaction]) {

    /** How many open clients hold this tape; changed only inside the registry's `compute`. */
    private[CassetteHttpClient] var holders: Int = 0
  }

  /**
   * The tape of every cassette file an open recording client holds in this JVM, by absolute, normalised path. A tape
   * leaves it when its last client is closed.
   */
  private val tapes = new java.util.concurrent.ConcurrentHashMap[Path, Tape]()

  /** Whether the file system resolves `..` by name, before following links: Windows does, POSIX does not. */
  private val DotDotByName: Boolean = java.io.File.separatorChar == '\\'

  /**
   * The file the cassette at `path` is, read and written: its real path, symbolic links resolved, so one file reached
   * through a linked directory or a link to it is one tape, and the key of that tape. For a file not written yet, its
   * nearest existing ancestor's real path and the rest of it. `..` is resolved as the file system does: on POSIX after
   * links (`link/../c.json` is beside the link's target), so it is not collapsed first; on Windows by name, before
   * links (`link/../c.json` is beside the link), so it is. The rest, which does not exist and so holds no link, is
   * collapsed either way.
   */
  private[testkit] def registryKey(path: Path, dotDotByName: Boolean = DotDotByName): Path = {
    val absolute = path.toAbsolutePath
    val start    = if (dotDotByName) absolute.normalize else absolute
    // every ancestor's real path, nearest first, then `start` itself should none resolve (an unmounted drive)
    val resolved = Iterator
      .iterate(Option(start))(_.flatMap(p => Option(p.getParent)))
      .takeWhile(_.isDefined)
      .flatten
      .flatMap(p => Try(p.toRealPath().resolve(p.relativize(start)).normalize).toOption)
    (resolved.take(1).toList :+ start.normalize).head
  }

  private def acquire(key: Path): Tape =
    tapes.compute(
      key,
      (_, existing) => {
        val tape = Option(existing).getOrElse(new Tape(Vector.empty))
        tape.holders += 1
        tape
      }
    )

  private def release(key: Path): Unit =
    tapes.computeIfPresent(
      key,
      (_, tape) => {
        tape.holders -= 1
        if (tape.holders <= 0) null else tape // null removes the entry from the map
      }
    ): Unit

  /** Whether an open recording client holds the cassette at `path`. */
  private[testkit] def registered(path: Path): Boolean = tapes.containsKey(registryKey(path))

  /** Header names no cassette compares: anything that may carry a credential. */
  private def isCredentialHeader(name: String): Boolean = {
    val lower = name.toLowerCase(java.util.Locale.ROOT)
    Redaction.isCredentialName(name) || Seq("auth", "key", "token", "secret", "cookie").exists(lower.contains)
  }

  private def matchedHeaderNames(names: Seq[String]): Result[Seq[String]] =
    names.find(isCredentialHeader) match {
      case Some(name) =>
        Left(
          ValidationError(
            "matchHeaders",
            s"$name may carry a credential: a cassette never compares it, and writes it as $Redacted"
          )
        )
      case None => Right(names.map(_.toLowerCase(java.util.Locale.ROOT)).distinct)
    }

  /**
   * A `401`, `403`, `429` or `5xx` answer: what `RecordNew` returns without writing, so a later run asks again. A
   * `401` or `403` is most often a stale or masked credential, not what the test means to record.
   */
  private def isNotKept(status: Int): Boolean = status == 401 || status == 403 || status == 429 || status >= 500

  private def writeCassette(path: Path, next: Vector[Interaction], maxCassetteBytes: Long): Result[Unit] = {
    val bytes = render(next).getBytes(UTF_8)
    if (bytes.length > maxCassetteBytes)
      Left(
        ValidationError(
          "cassette",
          s"recording this exchange would make the cassette $path ${bytes.length} bytes, over the $maxCassetteBytes-byte limit"
        )
      )
    else
      // the physical file, a symbolic link to it resolved, so the move replaces the file and keeps the link
      writeAtomically(registryKey(path), bytes, FilesMove).toResult.left
        .map(e => ConfigurationError(s"cannot write the cassette $path: ${e.message}"))
  }

  /** How a file is moved into place: `Files.move`, or a stand-in in the specs. */
  private[testkit] type Move = (Path, Path, Seq[CopyOption]) => Unit

  private val FilesMove: Move = (from, to, options) => Files.move(from, to, options*): Unit

  /**
   * Writes `bytes` to `target` whole: to a temporary file beside it, then moved over it, atomically where the file
   * system can, so a run killed mid-write leaves the old cassette or the new one, never half of one. A failed move
   * removes the temporary file.
   */
  private[testkit] def writeAtomically(target: Path, bytes: Array[Byte], move: Move): Try[Unit] = {
    val dir = target.toAbsolutePath.getParent
    for {
      _   <- Try(Files.createDirectories(dir))
      tmp <- Try(Files.createTempFile(dir, ".cassette-", ".tmp"))
      _ <- Try(Files.write(tmp, bytes))
        .flatMap(_ =>
          Try(move(tmp, target, Seq(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)))
            .recoverWith { case _: AtomicMoveNotSupportedException =>
              Try(move(tmp, target, Seq(StandardCopyOption.REPLACE_EXISTING)))
            }
        )
        .recoverWith { case failure =>
          Try(Files.deleteIfExists(tmp)).flatMap(_ => scala.util.Failure(failure))
        }
    } yield ()
  }

  // ---------------------------------------------------------------------------------------------------------------
  // The model: a request as recorded (redacted), and a response as recorded
  // ---------------------------------------------------------------------------------------------------------------

  /** A request body as a cassette keeps it, and compares it. */
  private[testkit] enum Body {
    case Empty
    case Json(value: ujson.Value)
    case Text(value: String)
    case Binary(base64: String)
  }

  final private[testkit] case class Sent(method: HttpMethod, url: String, headers: Seq[(String, String)], body: Body) {
    def describe: String = s"${method.name} $url"

    /** The value recorded for the header `name` (lower case), whatever case it was sent in. */
    def header(name: String): Option[String] =
      headers.collectFirst { case (k, v) if k.toLowerCase(java.util.Locale.ROOT) == name => v }
  }

  /**
   * A response as recorded. `masked` says whether recording masked a value of its body (a credential-named key or a
   * registered secret); `None`, for a cassette written before the field existed, means unknown, and [[wasMasked]]
   * then looks for the `[REDACTED]` marker in the body.
   */
  final private[testkit] case class Answer(
    status: Int,
    headers: Seq[(String, Seq[String])],
    body: Array[Byte],
    masked: Option[Boolean]
  ) {
    def wasMasked: Boolean = masked.getOrElse(new String(body, ISO_8859_1).contains(Redacted))
  }

  final private[testkit] case class Interaction(request: Sent, response: Answer)

  private val Redacted = Redaction.RedactionPlaceholder

  private def utf8(bytes: Array[Byte]): Option[String] =
    Try(
      UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString
    ).toOption

  private def requestBody(bytes: Array[Byte]): Body =
    if (bytes.isEmpty) Body.Empty
    else
      utf8(bytes) match {
        case None => Body.Binary(Base64.getEncoder.encodeToString(scrubbedBinary(bytes)))
        case Some(text) =>
          keyMasked(Redaction.scrubKnown(text)).flatMap(masked => Try(ujson.read(masked)).toOption) match {
            case Some(json) => Body.Json(canonical(json))
            case None       => Body.Text(Redaction.redact(text))
          }
      }

  private def redactResponseBody(bytes: Array[Byte]): Array[Byte] =
    utf8(bytes).fold(scrubbedBinary(bytes)) { text =>
      val scrubbed = Redaction.scrubKnown(text)
      keyMasked(scrubbed).getOrElse(scrubbed).getBytes(UTF_8)
    }

  /**
   * `bytes` that are not UTF-8, with every registered secret removed: read as ISO-8859-1, one character per byte, so a
   * secret written in ASCII inside them is found, and every other byte is written back as it was.
   */
  private def scrubbedBinary(bytes: Array[Byte]): Array[Byte] =
    Redaction.scrubKnown(new String(bytes, ISO_8859_1)).getBytes(ISO_8859_1)

  /**
   * `text`, when it is a JSON object or array, with the value under every credential-named key masked (and every echo
   * of such a value elsewhere in it), patched in place: every other string, number and space is kept as it was. `None`
   * for any other text. A JSON body's free text (a prompt, the model's answer) is left alone, so it is written and
   * matched exactly.
   *
   * A string inside it that holds JSON itself, as a tool call's `arguments` do in the chat-completions format, is
   * masked the same way, to `MaxNestedJson - 1` levels; a JSON string nested deeper is masked whole.
   */
  private def keyMasked(text: String): Option[String] = keyMasked(text, 0)

  private def keyMasked(text: String, depth: Int): Option[String] =
    StructuredRedaction.redactJsonText(text, Redacted, leaf = nestedMasked(_, depth + 1))

  /** [[keyMasked]] unpacks JSON held in a string at levels 1 to `MaxNestedJson - 1`; deeper is masked whole. */
  private val MaxNestedJson = 8

  private def nestedMasked(leaf: String, depth: Int): String =
    if (depth < MaxNestedJson) keyMasked(leaf, depth).getOrElse(leaf)
    else StructuredRedaction.redactJsonText(leaf, Redacted).fold(leaf)(_ => Redacted)

  /** `json` with every object's keys sorted, so two bodies that differ only in key order are equal and diff alike. */
  private def canonical(json: ujson.Value): ujson.Value = json match {
    case ujson.Obj(fields) => ujson.Obj.from(fields.toSeq.sortBy(_._1).map((k, v) => k -> canonical(v)))
    case ujson.Arr(items)  => ujson.Arr.from(items.map(canonical))
    case other             => other
  }

  /**
   * `url` with the value of every credential-named query parameter masked, and every registered secret removed. A
   * parameter named `key` counts as a credential: it is Google's API key parameter.
   */
  private[testkit] def redactUrl(url: String): String = {
    val q = url.indexOf('?')
    if (q < 0) Redaction.scrubKnown(withoutUserInfo(url))
    else
      Redaction.scrubKnown(withoutUserInfo(url.take(q))) + "?" +
        url.drop(q + 1).split("&", -1).map(redactParam).mkString("&")
  }

  /**
   * `url` with its userinfo (`user:password@`) replaced by `***@`, as core's `Redaction.url` does; a scheme-relative URL
   * (`//user:password@host/path`, as a `Location` header may hold) included.
   */
  private def withoutUserInfo(url: String): String = {
    val scheme = if (url.startsWith("//")) -1 else url.indexOf("://")
    if (scheme < 0 && !url.startsWith("//")) url
    else {
      val authority = if (scheme < 0) 2 else scheme + 3
      val slash     = url.indexOf('/', authority)
      val end       = if (slash < 0) url.length else slash
      val at        = url.lastIndexOf('@', end - 1)
      if (at < authority) url else url.take(authority) + "***@" + url.drop(at + 1)
    }
  }

  private def redactParam(param: String): String = {
    val eq = param.indexOf('=')
    // the name is checked decoded (`access%5Ftoken`) and written as it was sent
    if (eq >= 0 && isCredentialParam(param.take(eq))) s"${param.take(eq)}=$Redacted"
    else Redaction.scrubKnown(param)
  }

  private def isCredentialParam(name: String): Boolean = {
    val decoded = Try(java.net.URLDecoder.decode(name, UTF_8)).getOrElse(name)
    Seq(name, decoded).exists(n => Redaction.isCredentialName(n) || n.trim.equalsIgnoreCase("key"))
  }

  /**
   * The request headers whose values a cassette writes: they say how the body is encoded and which API version is
   * asked for, and carry no credential. Every other request header's value is written as `[REDACTED]`, since a custom
   * header can carry a gateway's token under any name (`cf-aig-authorization`, `Helicone-Auth`). Request headers are
   * not matched on replay, so masking them costs nothing.
   */
  private val WrittenRequestHeaders: Set[String] = Set(
    "accept",
    "accept-encoding",
    "anthropic-beta",
    "anthropic-version",
    "content-type",
    "openai-beta",
    "user-agent",
    "x-goog-api-client"
  )

  /** `headers` as written: the [[WrittenRequestHeaders]] and the `matched` ones scrubbed, every other one masked. */
  private def redactHeaders(headers: Map[String, String], matched: Seq[String]): Seq[(String, String)] =
    headers.toSeq.sortBy(_._1).map { (name, value) =>
      val lower = name.toLowerCase(java.util.Locale.ROOT)
      name -> (if (WrittenRequestHeaders(lower) || matched.contains(lower)) Redaction.scrubKnown(value) else Redacted)
    }

  private def redactResponseHeaders(headers: Map[String, Seq[String]]): Seq[(String, Seq[String])] =
    headers.toSeq.sortBy(_._1).map { (name, values) =>
      name -> {
        if (Redaction.isCredentialName(name)) Seq(Redacted)
        else if (UrlResponseHeaders(name.toLowerCase(java.util.Locale.ROOT))) values.map(redactUrl)
        else values.map(Redaction.scrubKnown)
      }
    }

  /** Response headers that hold a URL, which may carry a token in its query or a password in its userinfo. */
  private val UrlResponseHeaders: Set[String] = Set("location", "content-location")

  private def counted(n: Int, noun: String): String = if (n == 1) s"1 $noun" else s"$n ${noun}s"

  // ---------------------------------------------------------------------------------------------------------------
  // Why a request does not match
  // ---------------------------------------------------------------------------------------------------------------

  private val Absent = "(absent)"

  private def bodyDifference(recorded: Body, sent: Body): String =
    (recorded, sent) match {
      case (Body.Json(r), Body.Json(s)) =>
        val (at, was, is) = difference(r, s, "$")
        s"the body differs from the recorded one at $at: recorded $was, sent $is"
      case _ => s"the body differs from the recorded one (${kind(recorded)}, and ${kind(sent)} sent)"
    }

  private def kind(body: Body): String = body match {
    case Body.Empty     => "no body"
    case Body.Json(_)   => "a JSON body"
    case Body.Text(_)   => "a text body"
    case Body.Binary(_) => "a binary body"
  }

  /**
   * The first path, in sorted key and index order, at which `r` and `s` differ, with the two values there. Only for
   * values that are not equal: an object or array that differs has a key or index whose values differ, since ujson
   * compares them member by member.
   */
  private def difference(r: ujson.Value, s: ujson.Value, at: String): (String, String, String) =
    (r, s) match {
      case (ujson.Obj(rf), ujson.Obj(sf)) =>
        val key = (rf.keySet ++ sf.keySet).toSeq.sorted.filter(k => rf.get(k) != sf.get(k)).head
        member(rf.get(key), sf.get(key), s"$at.$key")
      case (ujson.Arr(ri), ujson.Arr(si)) =>
        val index = (0 until math.max(ri.size, si.size)).filter(i => ri.lift(i) != si.lift(i)).head
        member(ri.lift(index), si.lift(index), s"$at[$index]")
      case _ => (at, shown(r), shown(s))
    }

  private def member(r: Option[ujson.Value], s: Option[ujson.Value], at: String): (String, String, String) =
    (r, s) match {
      case (Some(a), Some(b)) => difference(a, b, at)
      case _                  => (at, r.fold(Absent)(shown), s.fold(Absent)(shown))
    }

  private def quoted(value: String): String = shown(ujson.Str(value))

  private def shown(value: ujson.Value): String = {
    val written = ujson.write(value)
    if (written.length > 80) written.take(80) + "..." else written
  }

  // ---------------------------------------------------------------------------------------------------------------
  // The file
  // ---------------------------------------------------------------------------------------------------------------

  private val Version = 1

  private def render(interactions: Vector[Interaction]): String =
    ujson.write(
      ujson.Obj("llm4sCassette" -> Version, "interactions" -> ujson.Arr.from(interactions.map(interactionJson))),
      indent = 2
    ) + "\n"

  private def interactionJson(interaction: Interaction): ujson.Value = {
    val request = ujson.Obj(
      "method"  -> interaction.request.method.name,
      "url"     -> interaction.request.url,
      "headers" -> ujson.Obj.from(interaction.request.headers.map((k, v) => k -> ujson.Str(v)))
    )
    requestBodyJson(interaction.request.body).foreach(request("body") = _)
    val response = ujson.Obj(
      "status"  -> interaction.response.status,
      "headers" -> ujson.Obj.from(interaction.response.headers.map((k, v) => k -> ujson.Arr.from(v.map(ujson.Str(_)))))
    )
    responseBodyJson(interaction.response.body).foreach(response("body") = _)
    interaction.response.masked.foreach(masked => response("masked") = masked)
    ujson.Obj("request" -> request, "response" -> response)
  }

  private def requestBodyJson(body: Body): Option[ujson.Value] = body match {
    case Body.Empty          => None
    case Body.Json(value)    => Some(ujson.Obj("json" -> value))
    case Body.Text(value)    => Some(ujson.Obj("text" -> value))
    case Body.Binary(base64) => Some(ujson.Obj("base64" -> base64))
  }

  private def responseBodyJson(bytes: Array[Byte]): Option[ujson.Value] =
    Option.when(bytes.nonEmpty)(
      utf8(bytes).fold(ujson.Obj("base64" -> Base64.getEncoder.encodeToString(bytes)))(t => ujson.Obj("text" -> t))
    )

  private def load(path: Path, maxCassetteBytes: Long): Result[Vector[Interaction]] = {
    val file = registryKey(path) // the file a write replaces
    if (!Files.exists(file))
      Left(
        ConfigurationError(s"the cassette $path does not exist: record it with CassetteMode.Record or RecordIfMissing")
      )
    else
      for {
        size <- Try(Files.size(file)).toResult
        _ <- Either.cond(
          size <= maxCassetteBytes,
          (),
          ConfigurationError(s"the cassette $path is $size bytes, over the $maxCassetteBytes-byte limit")
        )
        text         <- Try(Files.readString(file, UTF_8)).toResult
        interactions <- parse(path, text)
      } yield interactions
  }

  private def parse(path: Path, text: String): Result[Vector[Interaction]] = {
    def notACassette(why: String) = ConfigurationError(s"$path is not a cassette: $why")
    for {
      json    <- Try(ujson.read(text)).toOption.toRight(notACassette("it is not JSON"))
      fields  <- json.objOpt.toRight(notACassette("it is not a JSON object"))
      version <- fields.get("llm4sCassette").flatMap(_.numOpt).toRight(notACassette("it has no llm4sCassette version"))
      _ <- Either.cond(
        version == Version,
        (),
        ConfigurationError(s"the cassette $path is version ${ujson.write(version)}, and this llm4s reads version 1")
      )
      items <- fields.get("interactions").flatMap(_.arrOpt).toRight(notACassette("it has no interactions array"))
      read <- items.zipWithIndex.foldLeft[Result[Vector[Interaction]]](Right(Vector.empty)) { case (acc, (item, i)) =>
        acc.flatMap(done =>
          interaction(item)
            .map(done :+ _)
            .toRight(ConfigurationError(s"the cassette $path is not readable: interaction ${i + 1} is malformed"))
        )
      }
    } yield read
  }

  private def interaction(json: ujson.Value): Option[Interaction] =
    for {
      fields   <- json.objOpt
      request  <- fields.get("request").flatMap(_.objOpt)
      response <- fields.get("response").flatMap(_.objOpt)
      method   <- request.get("method").flatMap(_.strOpt).flatMap(m => HttpMethod.values.find(_.name == m))
      url      <- request.get("url").flatMap(_.strOpt)
      headers  <- request.get("headers").flatMap(_.objOpt).flatMap(h => all(h.toSeq)((k, v) => v.strOpt.map(k -> _)))
      body     <- readRequestBody(request.get("body"))
      status   <- response.get("status").flatMap(_.numOpt).map(_.toInt)
      answerHeaders <- response
        .get("headers")
        .flatMap(_.objOpt)
        .flatMap(h => all(h.toSeq)((k, v) => v.arrOpt.flatMap(a => all(a.toSeq)(_.strOpt)).map(k -> _)))
      answerBody <- readResponseBody(response.get("body"))
      masked     <- response.get("masked").fold(Option(Option.empty[Boolean]))(_.boolOpt.map(Some(_)))
    } yield Interaction(Sent(method, url, headers, body), Answer(status, answerHeaders, answerBody, masked))

  private def all[A, B](items: Seq[A])(f: A => Option[B]): Option[Seq[B]] = {
    val out = items.map(f)
    Option.when(out.forall(_.isDefined))(out.flatten)
  }

  private def readRequestBody(json: Option[ujson.Value]): Option[Body] =
    json.fold(Option(Body.Empty))(
      _.objOpt.map(_.toSeq).flatMap {
        case Seq(("json", value)) => Some(Body.Json(canonical(value)))
        case Seq(("text", value)) => value.strOpt.map(Body.Text(_))
        case Seq(("base64", value)) =>
          value.strOpt.filter(b => Try(Base64.getDecoder.decode(b)).isSuccess).map(Body.Binary(_))
        case _ => None
      }
    )

  private def readResponseBody(json: Option[ujson.Value]): Option[Array[Byte]] =
    json.fold(Option(Array.emptyByteArray))(
      _.objOpt.map(_.toSeq).flatMap {
        case Seq(("text", value))   => value.strOpt.map(_.getBytes(UTF_8))
        case Seq(("base64", value)) => value.strOpt.flatMap(b => Try(Base64.getDecoder.decode(b)).toOption)
        case _                      => None
      }
    )
}

/**
 * The error a [[CassetteHttpClient]] returns for a request no recorded interaction matches. It is never sent: replay
 * makes no live call.
 *
 * It is a type of its own, so a test can tell "the code sent something the recording does not have" apart from every
 * error a provider returns. It is not retryable.
 *
 * @param cassette the cassette file
 * @param request  the request, as `METHOD url` with its credentials masked
 * @param reason   why it matched nothing: no recording with its method and URL, every such recording already played,
 *                 or the first JSON path at which its body differs from the recording (`$.temperature: recorded
 *                 (absent), sent 0.2`)
 */
@Experimental
final case class CassetteMismatchError private (cassette: String, request: String, reason: String) extends LLMError {

  override def message: String = s"no recorded interaction in $cassette matches $request: $reason"

  override def context: Map[String, String] = Map("cassette" -> cassette, "request" -> request)
}

object CassetteMismatchError {

  /** Creates a [[CassetteMismatchError]]; [[CassetteHttpClient]] is what builds one in a test. */
  def apply(cassette: String, request: String, reason: String): CassetteMismatchError =
    new CassetteMismatchError(cassette, request, reason)
}
