package org.llm4s.agent.agui

/**
 * A JSON Patch applier written for the tests from RFC 6902 (sections 4.1 `add`, 4.2 `remove`, 4.3 `replace`, 5 error
 * handling) and RFC 6901 (JSON Pointer), independently of [[JsonPatch]]: the reference that [[JsonPatch.diff]]'s
 * output is checked against. Only the three operations the diff may emit are taken; any other is an error, as is a
 * path that does not evaluate. The document given is never changed: a copy is patched.
 */
object Rfc6902:

  /** `patch` applied to `doc`, in order; `Left` with the first failing operation's index and why. */
  def apply(patch: Seq[ujson.Value], doc: ujson.Value): Either[String, ujson.Value] =
    patch.zipWithIndex.foldLeft[Either[String, ujson.Value]](Right(ujson.copy(doc))) { case (acc, (op, i)) =>
      acc.flatMap(d => one(op, d).left.map(e => s"operation $i ($op): $e"))
    }

  /**
   * RFC 6901 section 3 and 4: `""` is the whole document; otherwise each `/`-prefixed token, `~1` read as `/` and then
   * `~0` as `~` (in that order, so `~01` is `~1`). A `~` followed by anything else is not a pointer.
   */
  def tokens(pointer: String): Either[String, Vector[String]] =
    if pointer.isEmpty then Right(Vector.empty)
    else if !pointer.startsWith("/") then Left(s"pointer '$pointer' does not start with /")
    else if "~[^01]|~$".r.findFirstIn(pointer).isDefined then Left(s"pointer '$pointer' has a bad ~ escape")
    else Right(pointer.drop(1).split("/", -1).toVector.map(_.replace("~1", "/").replace("~0", "~")))

  private def one(op: ujson.Value, doc: ujson.Value): Either[String, ujson.Value] =
    for
      obj    <- op.objOpt.toRight("not an object")
      name   <- obj.get("op").flatMap(_.strOpt).toRight("no op")
      path   <- obj.get("path").flatMap(_.strOpt).toRight("no path")
      tokens <- tokens(path)
      out <- name match
        case "add"     => obj.get("value").toRight("add has no value").flatMap(v => add(doc, tokens, v))
        case "remove"  => remove(doc, tokens)
        case "replace" => obj.get("value").toRight("replace has no value").flatMap(v => replace(doc, tokens, v))
        case other     => Left(s"op '$other' is not one the diff may emit")
    yield out

  /** RFC 6901 section 4: an array index is `0` or digits with no leading zero, below the array's length. */
  private def index(token: String, size: Int, allowEnd: Boolean): Either[String, Int] =
    if token == "-" && allowEnd then Right(size)
    else if !token.matches("0|[1-9][0-9]*") then Left(s"'$token' is not an array index")
    else
      val i = BigInt(token)
      if i < size || (allowEnd && i == size) then Right(i.toInt) else Left(s"index $token is out of bounds ($size)")

  /** The parent of the target and the last token; the parent must exist (RFC 6902 section 4.1). */
  private def parent(doc: ujson.Value, tokens: Vector[String]): Either[String, (ujson.Value, String)] =
    tokens.init
      .foldLeft[Either[String, ujson.Value]](Right(doc)) { (acc, t) =>
        acc.flatMap {
          case o: ujson.Obj => o.value.get(t).toRight(s"member '$t' does not exist")
          case a: ujson.Arr => index(t, a.value.size, allowEnd = false).map(a.value(_))
          case _            => Left(s"'$t' points into a scalar")
        }
      }
      .map(_ -> tokens.last)

  /** RFC 6902 section 4.1: the whole document replaced; a member set; an array element inserted (`-` appends). */
  private def add(doc: ujson.Value, tokens: Vector[String], value: ujson.Value): Either[String, ujson.Value] =
    if tokens.isEmpty then Right(ujson.copy(value))
    else
      parent(doc, tokens).flatMap {
        case (o: ujson.Obj, t) =>
          o.value(t) = ujson.copy(value)
          Right(doc)
        case (a: ujson.Arr, t) =>
          index(t, a.value.size, allowEnd = true).map { i =>
            a.value.insert(i, ujson.copy(value))
            doc
          }
        case (_, t) => Left(s"'$t' is added into a scalar")
      }

  /** RFC 6902 section 4.2: the target must exist; an array's later elements shift left. */
  private def remove(doc: ujson.Value, tokens: Vector[String]): Either[String, ujson.Value] =
    if tokens.isEmpty then Left("removing the whole document")
    else
      parent(doc, tokens).flatMap {
        case (o: ujson.Obj, t) =>
          o.value.remove(t).toRight(s"member '$t' does not exist").map(_ => doc)
        case (a: ujson.Arr, t) =>
          index(t, a.value.size, allowEnd = false).map { i =>
            a.value.remove(i)
            doc
          }
        case (_, t) => Left(s"'$t' is removed from a scalar")
      }

  /** RFC 6902 section 4.3: the target must exist; it is replaced. */
  private def replace(doc: ujson.Value, tokens: Vector[String], value: ujson.Value): Either[String, ujson.Value] =
    if tokens.isEmpty then Right(ujson.copy(value))
    else
      parent(doc, tokens).flatMap {
        case (o: ujson.Obj, t) if o.value.contains(t) =>
          o.value(t) = ujson.copy(value)
          Right(doc)
        case (a: ujson.Arr, t) =>
          index(t, a.value.size, allowEnd = false).map { i =>
            a.value(i) = ujson.copy(value)
            doc
          }
        case (_, t) => Left(s"'$t' does not exist to be replaced")
      }
