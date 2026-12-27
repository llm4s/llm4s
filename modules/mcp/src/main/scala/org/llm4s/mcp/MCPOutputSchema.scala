package org.llm4s.mcp

/**
 * Checks a tool result's `structuredContent` against the `outputSchema` the tool declared (#3406), as the MCP
 * specification asks a client to.
 *
 * The keywords a tool's output schema uses in practice are checked: `type` (one name or a list), `enum`, `const`,
 * `properties`, `required`, `additionalProperties` (`false` or a schema), `items`, `minItems`, `maxItems`,
 * `minLength`, `maxLength`, `minimum`, `maximum`, `exclusiveMinimum`, `exclusiveMaximum`, `patternProperties`,
 * `allOf`, `anyOf` and `oneOf`. Any other keyword, `$ref` and `format` among them, is not checked: a value is refused
 * only for a rule this validator understands, never for one it does not. So a `oneOf` branch that uses an unchecked
 * keyword can only be a possible match, never a certain one: `oneOf` fails only when no branch can match, or when two
 * branches certainly do; and `additionalProperties` is not enforced beside a `patternProperties` this validator cannot
 * read.
 */
private[mcp] object MCPOutputSchema {

  /** The most problems reported for one value; the rest are summed up. */
  private val MaxReported = 5

  /** How deep a schema is followed: far deeper than a real output schema, and a bound on a hostile one. */
  private val MaxDepth = 64

  /** How many schema nodes one validation visits at most; past that, the value is accepted, unchecked. */
  private val MaxSteps = 100000

  /** Keywords that constrain a value but are not checked: a schema using one has an unknown outcome. */
  private val Unchecked: Set[String] = Set(
    "$ref",
    "$dynamicRef",
    "$recursiveRef",
    "not",
    "if",
    "then",
    "else",
    "dependentSchemas",
    "dependentRequired",
    "dependencies",
    "unevaluatedProperties",
    "unevaluatedItems",
    "propertyNames",
    "contains",
    "prefixItems",
    "uniqueItems",
    "pattern",
    "format",
    "multipleOf",
    "minProperties",
    "maxProperties"
  )

  /** A JSON Schema regular expression, `None` when Java cannot read it. */
  private def regex(pattern: String): Option[java.util.regex.Pattern] =
    scala.util.Try(java.util.regex.Pattern.compile(pattern)).toOption

  /** `Right(())` when `value` satisfies `schema`, otherwise the problems found, each naming the path to the value. */
  def validate(value: ujson.Value, schema: ujson.Value): Either[List[String], Unit] = {
    val check = new Check()
    check.problems(value, schema, "$", 0) match {
      // past the step budget the rest went unchecked, and a problem may rest on that (a oneOf branch cut short
      // "matching"): the value is accepted rather than refused on work not done
      case _ if check.exhausted => Right(())
      case Nil                  => Right(())
      case found if found.size > MaxReported =>
        Left(found.take(MaxReported) :+ s"and ${found.size - MaxReported} more")
      case found => Left(found)
    }
  }

  /** One validation: counts the schema nodes visited, so `anyOf` nested in `anyOf` cannot take exponential time. */
  final private class Check {
    private var steps = 0

    /** Whether the step budget ran out, so part of the value was not checked. */
    def exhausted: Boolean = steps > MaxSteps

    def problems(value: ujson.Value, schema: ujson.Value, path: String, depth: Int): List[String] =
      steps += 1
      // a server's schema nested deeper, or larger, than any real one is not followed further
      if (depth > MaxDepth || steps > MaxSteps) Nil
      else
        schema match {
          case ujson.Bool(false) => List(s"$path: no value is allowed here")
          case s: ujson.Obj      => objectSchema(value, s.value, path, depth + 1)
          case _                 => Nil // `true`, or not a schema: anything goes
        }

    private def objectSchema(
      value: ujson.Value,
      s: scala.collection.Map[String, ujson.Value],
      path: String,
      depth: Int
    ): List[String] = {
      val typeProblems = s.get("type").toList.flatMap { t =>
        val names = t.arrOpt.map(_.flatMap(_.strOpt).toList).getOrElse(t.strOpt.toList)
        if (names.isEmpty || names.exists(typeMatches(value, _))) Nil
        else List(s"$path: expected ${names.mkString(" or ")}, got ${typeName(value)}")
      }
      // the other keywords are checked only for a value of the right type, so one mistake is reported once
      if (typeProblems.nonEmpty) typeProblems
      else
        List(
          s.get("enum").flatMap(_.arrOpt).toList.flatMap { allowed =>
            if (allowed.contains(value)) Nil else List(s"$path: not one of the allowed values")
          },
          s.get("const").toList.flatMap(c => if (c == value) Nil else List(s"$path: not the required value")),
          objectKeywords(value, s, path, depth),
          arrayKeywords(value, s, path, depth),
          stringKeywords(value, s, path),
          numberKeywords(value, s, path),
          combinators(value, s, path, depth)
        ).flatten
    }

    private def objectKeywords(
      value: ujson.Value,
      s: scala.collection.Map[String, ujson.Value],
      path: String,
      depth: Int
    ): List[String] = value match {
      case obj: ujson.Obj =>
        val fields = obj.value
        val properties =
          s.get("properties").flatMap(_.objOpt).getOrElse(scala.collection.Map.empty[String, ujson.Value])
        val missing = s.get("required").flatMap(_.arrOpt).toList.flatMap(_.flatMap(_.strOpt)).collect {
          case key if !fields.contains(key) => s"$path: missing required property '$key'"
        }
        val declared = properties.toList.flatMap { case (key, sub) =>
          fields.get(key).toList.flatMap(problems(_, sub, s"$path.$key", depth))
        }
        val patterns = s.get("patternProperties").flatMap(_.objOpt).toList.flatMap(_.toList).map { case (p, sub) =>
          (regex(p), sub)
        }
        val patterned = patterns.flatMap {
          case (Some(re), sub) =>
            fields.toList.collect {
              case (key, v) if re.matcher(key).find() => problems(v, sub, s"$path.$key", depth)
            }.flatten
          case (None, _) => Nil
        }
        def matchesPattern(key: String) = patterns.exists(_._1.exists(_.matcher(key).find()))
        // a pattern Java cannot read might cover any field, so no field is known to be additional
        val additionalKnown = patterns.forall(_._1.isDefined)
        val extra = s.get("additionalProperties").filter(_ => additionalKnown).toList.flatMap { additional =>
          fields.toList.filterNot(f => properties.contains(f._1) || matchesPattern(f._1)).flatMap { case (key, v) =>
            additional match {
              case ujson.Bool(false) => List(s"$path: property '$key' is not allowed")
              case sub               => problems(v, sub, s"$path.$key", depth)
            }
          }
        }
        missing ++ declared ++ patterned ++ extra
      case _ => Nil
    }

    private def arrayKeywords(
      value: ujson.Value,
      s: scala.collection.Map[String, ujson.Value],
      path: String,
      depth: Int
    ): List[String] = value match {
      case arr: ujson.Arr =>
        val items = arr.value.toList
        // a schema object or a boolean (`items: false` allows no item); the older array form is not checked
        val each = s.get("items").filter(i => i.objOpt.isDefined || i.boolOpt.isDefined).toList.flatMap { sub =>
          // `items` covers the positions after `prefixItems` (2020-12); the prefix itself is not checked
          val prefix = s.get("prefixItems").flatMap(_.arrOpt).fold(0)(_.size)
          items.zipWithIndex.drop(prefix).flatMap { case (v, i) => problems(v, sub, s"$path[$i]", depth) }
        }
        each ++
          bound(s, "minItems", path)(n => items.size >= n, n => s"at least $n items") ++
          bound(s, "maxItems", path)(n => items.size <= n, n => s"at most $n items")
      case _ => Nil
    }

    private def stringKeywords(
      value: ujson.Value,
      s: scala.collection.Map[String, ujson.Value],
      path: String
    ): List[String] = value match {
      case ujson.Str(text) =>
        val length = text.codePointCount(0, text.length)
        bound(s, "minLength", path)(n => length >= n, n => s"at least $n characters") ++
          bound(s, "maxLength", path)(n => length <= n, n => s"at most $n characters")
      case _ => Nil
    }

    private def numberKeywords(
      value: ujson.Value,
      s: scala.collection.Map[String, ujson.Value],
      path: String
    ): List[String] = value match {
      case ujson.Num(x) =>
        bound(s, "minimum", path)(x >= _, n => s"at least $n") ++
          bound(s, "maximum", path)(x <= _, n => s"at most $n") ++
          bound(s, "exclusiveMinimum", path)(x > _, n => s"more than $n") ++
          bound(s, "exclusiveMaximum", path)(x < _, n => s"less than $n")
      case _ => Nil
    }

    private def bound(s: scala.collection.Map[String, ujson.Value], keyword: String, path: String)(
      holds: Double => Boolean,
      expected: String => String
    ): List[String] =
      s.get(keyword).flatMap(_.numOpt).toList.flatMap { n =>
        if (holds(n)) Nil else List(s"$path: expected ${expected(render(n))}")
      }

    private def combinators(
      value: ujson.Value,
      s: scala.collection.Map[String, ujson.Value],
      path: String,
      depth: Int
    ): List[String] = {
      def schemas(keyword: String) = s.get(keyword).flatMap(_.arrOpt).map(_.toList)
      val all                      = schemas("allOf").toList.flatMap(_.flatMap(problems(value, _, path, depth)))
      val any = schemas("anyOf").toList.flatMap { options =>
        if (options.exists(problems(value, _, path, depth).isEmpty)) Nil else List(s"$path: matches none of anyOf")
      }
      val one = schemas("oneOf").toList.flatMap { options =>
        // a branch with a keyword this validator does not check may match or not: it counts as possible, not certain
        val possible = options.filter(problems(value, _, path, depth).isEmpty)
        val certain  = possible.count(fullyChecked(_, 0))
        if (possible.isEmpty) List(s"$path: matches none of oneOf")
        else if (certain > 1) List(s"$path: matches $certain of oneOf, not exactly one")
        else Nil
      }
      all ++ any ++ one
    }
  }

  /** Whether `schema` uses no keyword this validator leaves unchecked, at any depth it follows. */
  private def fullyChecked(schema: ujson.Value, depth: Int): Boolean =
    if (depth > MaxDepth) false
    else
      schema match {
        case o: ujson.Obj =>
          !o.value.keys.exists(Unchecked.contains) &&
          o.value.get("patternProperties").flatMap(_.objOpt).forall(_.keys.forall(regex(_).isDefined)) &&
          o.value.forall { case (key, v) =>
            key match {
              case "properties" | "patternProperties" | "$defs" | "definitions" =>
                v.objOpt.forall(_.values.forall(fullyChecked(_, depth + 1)))
              case "allOf" | "anyOf" | "oneOf"      => v.arrOpt.forall(_.forall(fullyChecked(_, depth + 1)))
              case "items" if v.arrOpt.isDefined    => false // the array form is not checked
              case "items" | "additionalProperties" => fullyChecked(v, depth + 1)
              case _                                => true
            }
          }
        case _ => true
      }

  private def render(n: Double): String = if (n.isWhole) n.toLong.toString else n.toString

  private def typeMatches(value: ujson.Value, name: String): Boolean = (name, value) match {
    case ("object", _: ujson.Obj)   => true
    case ("array", _: ujson.Arr)    => true
    case ("string", _: ujson.Str)   => true
    case ("number", _: ujson.Num)   => true
    case ("integer", ujson.Num(x))  => x.isWhole
    case ("boolean", _: ujson.Bool) => true
    case ("null", ujson.Null)       => true
    case _                          => false
  }

  private def typeName(value: ujson.Value): String = value match {
    case _: ujson.Obj  => "object"
    case _: ujson.Arr  => "array"
    case _: ujson.Str  => "string"
    case _: ujson.Num  => "number"
    case _: ujson.Bool => "boolean"
    case ujson.Null    => "null"
  }
}
