package org.llm4s.util

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64

import org.llm4s.security.{ KnownSecrets, Secret }

import scala.util.{ Random, Try }

/**
 * The differential corpus of the layered redaction (#1932, #1965), rebuilt from #1959's harness as an on-demand tool:
 * `sbt redactionCorpus`. Not a CI gate. It generates a seeded corpus per layer, redacts each case through every
 * facade entry point that applies, and reports the leaks per layer:
 *
 *  - '''A''': a registered `Secret`, raw, JSON-escaped, URL-encoded or as Basic base64, inside generated JSON, Python
 *    repr, query strings, prose and stderr. Every survival is a leak. Must be zero.
 *  - '''B1''': generated JSON with secrets under sensitive keys at any depth, as text and as a `ujson.Value`. A
 *    survival, output that does not parse, or a changed shape is a leak. Must be zero.
 *  - '''B2''': free text in the shapes of the B2 contract's clause 1 at escape depths 0 to 3, and detector tokens
 *    (clause 2). Every survival is reported; the contract makes it a defect.
 *
 * Exits with status 1 when A or B1 leaks, so it can be scripted.
 */
object RedactionCorpus {

  private val SensitiveKeys = Seq(
    "password",
    "api_key",
    "apiKey",
    "token",
    "client_secret",
    "access_token",
    "x-api-key",
    "Authorization",
    "db_password",
    "api_keys",
    "secrets",
    "credentials",
    "private_key",
    "Set-Cookie"
  )

  final case class Result(layer: String, cases: Int, leaks: Vector[String])

  def main(args: Array[String]): Unit = {
    val seed    = args.headOption.flatMap(_.toLongOption).getOrElse(1965L)
    val perCase = args.lift(1).flatMap(_.toIntOption).getOrElse(2000)
    val results = Seq(
      layerA(new Random(seed), perCase),
      layerB1(new Random(seed + 1), perCase),
      layerB2(new Random(seed + 2), perCase)
    )
    results.foreach { r =>
      println(f"layer ${r.layer}%-3s cases ${r.cases}%6d  leaks ${r.leaks.size}%5d")
      r.leaks.take(5).foreach(l => println(s"    e.g. $l"))
    }
    if (results.exists(r => r.layer != "B2" && r.leaks.nonEmpty)) sys.exit(1)
  }

  private def marker(rnd: Random): String = "Zq" + rnd.alphanumeric.take(10).mkString + "Q9"

  private def pyRepr(s: String): String = "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"

  private def carriers(rnd: Random, payload: String): String = rnd.nextInt(7) match {
    case 0 => ujson.Obj("error" -> ujson.Obj("message" -> s"bad $payload here")).render()
    case 1 => s"{'detail': ${pyRepr(s"got $payload")}}"
    case 2 => s"https://h.example/x?a=1&q=${URLEncoder.encode(payload, StandardCharsets.UTF_8)}"
    case 3 => s"Traceback (most recent call last):\n  File \"x.py\"\nValueError: $payload\n"
    case 4 => s"the request with $payload failed, it's broken"
    case 5 => ujson.Obj("o" -> ujson.Obj("m" -> payload).render()).render()
    case _ => s"""{"m": "$payload" """ // not JSON
  }

  /** Every facade entry point a diagnostic text can take. */
  private def outputs(text: String): Seq[(String, String)] = Seq(
    "redact"       -> Redaction.redact(text),
    "safeBody"     -> Redaction.safeBody(text, 1 << 20),
    "scrubKnown"   -> Redaction.scrubKnown(text),
    "redact(json)" -> Redaction.redact(ujson.Obj("t" -> text)).render()
  )

  private def layerA(rnd: Random, n: Int): Result = KnownSecrets.isolated {
    val leaks = Vector.newBuilder[String]
    (1 to n).foreach { _ =>
      val raw = marker(rnd) + Seq("", "\"q", "'s", "/x+y", "&z=1").apply(rnd.nextInt(5))
      val form = rnd.nextInt(4) match {
        case 0 => Secret(raw); raw
        case 1 => Secret(raw); ujson.Str(raw).render().drop(1).dropRight(1)
        case 2 => Secret(raw); URLEncoder.encode(raw, StandardCharsets.UTF_8)
        case _ =>
          Secret.basic("user", raw)
          Base64.getEncoder.encodeToString(s"user:$raw".getBytes(StandardCharsets.UTF_8))
      }
      val text = carriers(rnd, form)
      outputs(text).foreach((entry, out) => if (out.contains(form) || out.contains(raw)) leaks += s"$entry: $text")
    }
    Result("A", n, leaks.result())
  }

  private def genJson(rnd: Random, depth: Int, planted: scala.collection.mutable.Buffer[String]): ujson.Value =
    if (depth == 0 || rnd.nextInt(3) == 0) rnd.nextInt(4) match {
      case 0 => ujson.Str(rnd.alphanumeric.take(6).mkString)
      case 1 => ujson.Num(rnd.nextInt(1000).toDouble)
      case 2 => ujson.Bool(rnd.nextBoolean())
      case _ => ujson.Null
    }
    else if (rnd.nextBoolean())
      ujson.Arr.from((0 until rnd.nextInt(4)).map(_ => genJson(rnd, depth - 1, planted)))
    else {
      val obj = ujson.Obj()
      (0 until 1 + rnd.nextInt(4)).foreach { i =>
        if (rnd.nextInt(3) == 0) {
          val s = marker(rnd) + Seq("", "\"", "\\", " x", "\n").apply(rnd.nextInt(5))
          planted += s
          obj(SensitiveKeys(rnd.nextInt(SensitiveKeys.size))) = rnd.nextInt(3) match {
            case 0 => ujson.Str(s)
            case 1 => ujson.Arr(s, ujson.Obj("v" -> s))
            case _ => ujson.Obj("value" -> s, "more" -> genJson(rnd, depth - 1, scala.collection.mutable.Buffer.empty))
          }
        } else obj(s"k$i") = genJson(rnd, depth - 1, planted)
      }
      obj
    }

  private def shape(v: ujson.Value): ujson.Value = v match {
    case ujson.Obj(fs) => ujson.Obj.from(fs.map((k, c) => k -> shape(c)))
    case ujson.Arr(xs) => ujson.Arr.from(xs.map(shape))
    case _             => ujson.Null
  }

  private def layerB1(rnd: Random, n: Int): Result = {
    val leaks = Vector.newBuilder[String]
    (1 to n).foreach { _ =>
      val planted = scala.collection.mutable.Buffer.empty[String]
      val doc     = ujson.Obj("root" -> genJson(rnd, 4, planted), "api_key" -> "ZqRootSecretQ9")
      planted += "ZqRootSecretQ9"
      val text   = ujson.write(doc, indent = if (rnd.nextBoolean()) 2 else -1)
      val asText = Redaction.redact(text)
      val asTree = Redaction.redact(doc).render()
      Seq("text" -> asText, "tree" -> asTree).foreach { (entry, out) =>
        val parsed = Try(ujson.read(out)).toOption
        val leaked = planted.exists(p => out.contains(ujson.Str(p).render().drop(1).dropRight(1)))
        if (leaked || parsed.isEmpty || parsed.exists(shape(_) != shape(doc))) leaks += s"$entry: $text"
      }
    }
    Result("B1", n, leaks.result())
  }

  private def escape(s: String): String = ujson.Str(s).render().drop(1).dropRight(1)

  private def layerB2(rnd: Random, n: Int): Result = {
    val leaks  = Vector.newBuilder[String]
    val tokens = Seq("sk-abcdefghijklmnopqrstuvwx", "AKIAABCDEFGHIJKLMNOP", "pa-abcdefghijklmnopqrstuvwx")
    (1 to n).foreach { _ =>
      val m   = marker(rnd)
      val key = SensitiveKeys(rnd.nextInt(SensitiveKeys.size))
      val field = rnd.nextInt(8) match {
        case 0 => s"$key=$m"
        case 1 => s"$key: $m"
        case 2 => s""""$key": "$m""""
        case 3 => s"'$key': ${pyRepr(m)}"
        case 4 => s"$key = '$m x'"
        case 5 => s"?a=1&$key=$m&b=2"
        case 6 => s"{'$key': ('$m', '$m')}"
        case _ => s"key ${tokens(rnd.nextInt(tokens.size))} here"
      }
      val probe = if (field.startsWith("key ")) field.drop(4).takeWhile(_ != ' ') else m
      val text  = (0 until rnd.nextInt(4)).foldLeft(s"it's $field, ok")((t, _) => "x \"" + escape(t) + "\" y")
      val out   = Redaction.redact(text)
      if (out.contains(probe)) leaks += text
    }
    Result("B2", n, leaks.result())
  }
}
