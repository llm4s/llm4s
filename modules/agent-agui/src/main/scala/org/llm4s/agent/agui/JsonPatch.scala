package org.llm4s.agent.agui

import org.llm4s.annotation.Experimental

/**
 * The RFC 6902 JSON Patch a `STATE_DELTA` carries (design `docs/superpowers/specs/2026-12-01-agui-protocol-design.md`,
 * decision 5): [[diff]] answers a patch of `add`, `remove` and `replace` operations only, with paths written as RFC 6901
 * JSON Pointers. No dependency: the three operations fit here, and the module stays dependency-free.
 *
 * The patch is correct, not minimal: an object's members are compared by name, and an array's elements by index (the
 * shared prefix diffed element by element, then trailing elements added in order or removed from the end). An element
 * inserted at the front of an array therefore replaces every element after it. A change of the root's kind is one
 * `replace` at the empty pointer, which names the whole document.
 */
@Experimental
object JsonPatch:

  /** The operations taking `from` to `to`, in the order they apply; empty when the two are equal. */
  def diff(from: ujson.Value, to: ujson.Value): Vector[ujson.Obj] =
    val out = Vector.newBuilder[ujson.Obj]
    walk(Vector.empty, from, to, out)
    out.result()

  /**
   * The RFC 6901 pointer of `tokens`: each prefixed with `/`, `~` written `~0` and `/` written `~1` (in that order, so a
   * `~1` in a key is `~01`); the empty pointer for no tokens.
   */
  def pointer(tokens: Seq[String]): String =
    tokens.map(t => "/" + t.replace("~", "~0").replace("/", "~1")).mkString

  private def walk(path: Vector[String], from: ujson.Value, to: ujson.Value, out: Builder): Unit =
    (from, to) match
      case _ if from == to => ()
      case (a: ujson.Obj, b: ujson.Obj) =>
        a.value.keys.filterNot(b.value.contains).foreach(k => out += op("remove", path :+ k, None))
        a.value.foreach((k, v) => b.value.get(k).foreach(w => walk(path :+ k, v, w, out)))
        b.value.foreach((k, w) => if !a.value.contains(k) then out += op("add", path :+ k, Some(w)))
      case (a: ujson.Arr, b: ujson.Arr) =>
        val shared = math.min(a.value.size, b.value.size)
        (0 until shared).foreach(i => walk(path :+ i.toString, a.value(i), b.value(i), out))
        (shared until b.value.size).foreach(i => out += op("add", path :+ i.toString, Some(b.value(i))))
        // from the end, so each index still names the element it removes
        (a.value.size - 1 to shared by -1).foreach(i => out += op("remove", path :+ i.toString, None))
      case _ => out += op("replace", path, Some(to))

  private type Builder = collection.mutable.Builder[ujson.Obj, Vector[ujson.Obj]]

  private def op(name: String, path: Vector[String], value: Option[ujson.Value]): ujson.Obj =
    val o = ujson.Obj("op" -> name, "path" -> pointer(path))
    value.foreach(v => o("value") = ujson.copy(v))
    o
