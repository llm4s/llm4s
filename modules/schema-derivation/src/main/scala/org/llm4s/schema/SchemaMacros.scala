package org.llm4s.schema

import scala.quoted.*

/**
 * Compile-time helpers of the derivation. Scala 3's `Mirror` carries a type's field names and types but not its
 * annotations, and cannot walk a type to detect recursion or to see how a sealed hierarchy is built, so
 * those things are done here, confined to this object.
 *
 * Internal to the module: `inline` code in [[SchemaOf]] expands at the user's call site, and the compiler gives it
 * the access it needs.
 */
private[schema] object SchemaMacros {

  /** The `@description` of each constructor parameter of `A`, in declaration order. */
  inline def fieldDescriptions[A]: List[Option[String]] = ${ fieldAnnotationsImpl[A]("org.llm4s.schema.description") }

  /** The `@upickle.implicits.key` of each constructor parameter of `A`: the name uPickle writes the field under. */
  inline def fieldKeys[A]: List[Option[String]] = ${ fieldAnnotationsImpl[A]("upickle.implicits.key") }

  /**
   * The tag uPickle writes for each of `Cases`, the case types of the enum or sealed hierarchy `A`, in order: the
   * case's `@upickle.implicits.key`, else its name, with the path in front that uPickle adds when the cases are not
   * all declared in one place (see `caseTag`).
   */
  inline def caseTags[A, Cases <: Tuple]: List[String] = ${ caseTagsImpl[A, Cases] }

  /** The `@description` of each of `Cases`, the case types of the enum or sealed hierarchy `A`, in order. */
  inline def caseDescriptions[A, Cases <: Tuple]: List[Option[String]] = ${ caseDescriptionsImpl[A, Cases] }

  /**
   * The key uPickle writes a case of the sum `A` with fields under, which holds the case's tag: the sum's
   * `@upickle.implicits.key`, else `"$type"`.
   */
  inline def discriminator[A]: String = ${ discriminatorImpl[A] }

  /**
   * Whether every case of the enum or sealed hierarchy `A` is a singleton (an enum case or case object without
   * fields), which uPickle writes as a bare string. A constant, so that `inline if` can branch on it.
   */
  transparent inline def singletons[A]: Boolean = ${ singletonsImpl[A] }

  /** The `@description` of the type `A` itself. */
  inline def typeDescription[A]: Option[String] = ${ typeDescriptionImpl[A] }

  /**
   * Fails compilation, naming the type, if `A` is a tuple or a named tuple (see [[checkNamedTuple]]), refers to itself or is (or holds) a
   * sealed hierarchy nested in another or with a generic case. A type with a hand-written `given SchemaOf` of its own, other than the one being
   * derived, is not looked into: its schema is whatever that given says. When that given itself derives a type
   * that reaches back to `A`, the recursion is not visible here; building the schema then fails at run time
   * instead (see `SchemaOf.product`).
   */
  inline def check[A]: Unit = ${ checkImpl[A]('{ false }) }

  /**
   * As [[check]] for the named tuple `A`, which is described by `SchemaOf.namedTuple` rather than refused: its
   * element types are checked as a case class's fields are.
   */
  inline def checkNamedTuple[A]: Unit = ${ checkImpl[A]('{ true }) }

  /** The named tuple `A` as it is written in code, `(city: String, days: Int)`, without package prefixes. */
  inline def shortName[A]: String = ${ shortNameImpl[A] }

  // The element types of a tuple type, written either as `TupleN[...]` or as `h *: t`
  private def elements(using q: Quotes)(t: q.reflect.TypeRepr): Option[List[q.reflect.TypeRepr]] = {
    import q.reflect.*
    t.dealias match {
      case AppliedType(tycon, List(h, tail)) if tycon.typeSymbol == TypeRepr.of[*:].typeSymbol =>
        elements(tail).map(h :: _)
      case t if t =:= TypeRepr.of[EmptyTuple]                                              => Some(Nil)
      case AppliedType(tycon, args) if tycon.typeSymbol.fullName.startsWith("scala.Tuple") => Some(args)
      case _                                                                               => None
    }
  }

  private def shortNameImpl[A: Type](using q: Quotes): Expr[String] = {
    import q.reflect.*

    def show(t: TypeRepr): String = t match {
      case AppliedType(_, List(names, values)) if t <:< TypeRepr.of[NamedTuple.AnyNamedTuple] =>
        (elements(names), elements(values)) match {
          case (Some(ns), Some(vs)) if ns.size == vs.size =>
            ns.zip(vs)
              .map { case (n, v) =>
                val name = n match {
                  case ConstantType(StringConstant(text)) => text
                  case other                              => other.show(using Printer.TypeReprShortCode)
                }
                s"$name: ${show(v)}"
              }
              .mkString("(", ", ", ")")
          case _ => t.show(using Printer.TypeReprShortCode)
        }
      case AppliedType(tycon, args) if args.nonEmpty && !(t <:< TypeRepr.of[Tuple]) =>
        s"${tycon.show(using Printer.TypeReprShortCode)}[${args.map(show).mkString(", ")}]"
      case _ => t.show(using Printer.TypeReprShortCode)
    }

    Expr(show(TypeRepr.of[A]))
  }

  // The string an annotation of `A`, or of the part of it that `of` names, was given: any constant string, and a
  // compile error when it is not one (#2951).
  private def stringArgument[A: Type](using q: Quotes)(annotation: q.reflect.Term, of: String): String = {
    import q.reflect.*
    ConstantStrings.read(annotation, s"Cannot derive SchemaOf[${TypeRepr.of[A].show}]", of)
  }

  private def fieldAnnotationsImpl[A: Type](annotationClass: String)(using q: Quotes): Expr[List[Option[String]]] = {
    import q.reflect.*
    val annotation = Symbol.requiredClass(annotationClass)
    val parameters = TypeRepr.of[A].typeSymbol.primaryConstructor.paramSymss.flatten.filterNot(_.isType)
    Expr.ofList(
      parameters.map(p => Expr(p.getAnnotation(annotation).map(a => stringArgument[A](a, s"field ${p.name}"))))
    )
  }

  private def caseTagsImpl[A: Type, Cases: Type](using q: Quotes): Expr[List[String]] =
    Expr(caseTypes[Cases].map(c => caseAnnotation[A](c, "upickle.implicits.key").getOrElse(caseTag(c))))

  private def caseDescriptionsImpl[A: Type, Cases: Type](using q: Quotes): Expr[List[Option[String]]] =
    Expr(caseTypes[Cases].map(caseAnnotation[A](_, "org.llm4s.schema.description")))

  private def caseTypes[Cases: Type](using q: Quotes): List[q.reflect.TypeRepr] = {
    import q.reflect.*
    elements(TypeRepr.of[Cases])
      .getOrElse(report.errorAndAbort(s"Unexpected case types: ${TypeRepr.of[Cases].show}"))
  }

  // An enum case without parameters is a term, whose type is that of the enum; any other case has a class of its own.
  private def caseSymbol(using q: Quotes)(caseType: q.reflect.TypeRepr): q.reflect.Symbol =
    if (caseType.termSymbol.isNoSymbol) caseType.typeSymbol else caseType.termSymbol

  // The string the annotation of a case of `A` was given. A case object's annotations sit on its class.
  private def caseAnnotation[A: Type](using
    q: Quotes
  )(caseType: q.reflect.TypeRepr, annotationClass: String): Option[String] = {
    import q.reflect.*
    val annotation = Symbol.requiredClass(annotationClass)
    val symbol     = caseSymbol(caseType)
    List(symbol, symbol.moduleClass, symbol.companionModule)
      .filterNot(_.isNoSymbol)
      .flatMap(_.getAnnotation(annotation))
      .map(a => stringArgument[A](a, s"case ${symbol.name.stripSuffix("$")}"))
      .headOption
  }

  /**
   * The tag uPickle's derived `ReadWriter` gives a case without a key, as its own macro `shortTagName` works it out:
   * an enum's case is written as its name; a sealed trait's as its full name without the leading segments that it
   * shares with every case of the sealed types it extends. So cases declared side by side are written as their names,
   * and `Order.Failed` and `Payment.Failed`, in two objects of the trait's companion, with the object in front.
   */
  private def caseTag(using q: Quotes)(caseType: q.reflect.TypeRepr): String = {
    import q.reflect.*
    if (caseType <:< TypeRepr.of[scala.reflect.Enum]) caseSymbol(caseType).name
    else {
      def segments(symbol: Symbol): List[String] = symbol.fullName.split('.').toList
      val own                                    = segments(caseType.typeSymbol)
      val siblings =
        caseType.baseClasses.filter(_.flags.is(Flags.Sealed)).flatMap(_.children).filter(_.flags.is(Flags.Case))
      val paths  = own :: siblings.map(segments)
      val shared = (0 until paths.map(_.size).max - 1).takeWhile(i => paths.map(_.lift(i)).distinct.size == 1).size
      own.drop(shared).map(_.filter(_ != '$')).mkString(".")
    }
  }

  private def singletonsImpl[A: Type](using q: Quotes): Expr[Boolean] = {
    import q.reflect.*
    Expr(TypeRepr.of[A].typeSymbol.children.forall(child => child.isTerm || child.flags.is(Flags.Module)))
  }

  private def discriminatorImpl[A: Type](using q: Quotes): Expr[String] = {
    import q.reflect.*
    val annotation = Symbol.requiredClass("upickle.implicits.key")
    val symbol     = TypeRepr.of[A].typeSymbol
    Expr(symbol.getAnnotation(annotation).map(a => stringArgument[A](a, symbol.name)).getOrElse("$type"))
  }

  private def typeDescriptionImpl[A: Type](using q: Quotes): Expr[Option[String]] = {
    import q.reflect.*
    val annotation = Symbol.requiredClass("org.llm4s.schema.description")
    val symbol     = TypeRepr.of[A].typeSymbol
    Expr(symbol.getAnnotation(annotation).map(a => stringArgument[A](a, symbol.name)))
  }

  private def checkImpl[A: Type](namedTupleRoot: Expr[Boolean])(using q: Quotes): Expr[Unit] = {
    import q.reflect.*

    val namedTupleAllowed = namedTupleRoot.valueOrAbort

    def fail(message: String): Nothing = report.errorAndAbort(message)

    val root = TypeRepr.of[A]

    // How deep one class may nest inside itself, with different type arguments, before it counts as recursive.
    val maxSameClassDepth = 16

    def isSingleton(child: Symbol): Boolean = child.isTerm || child.flags.is(Flags.Module)

    def recursive(name: String): Nothing =
      fail(
        s"Cannot derive SchemaOf[${root.show}]: $name refers to itself. A recursive type " +
          "needs a JSON Schema $ref, which llm4s-core's schema model cannot express."
      )

    val isNamedTuple =
      root <:< TypeRepr.of[NamedTuple.AnyNamedTuple] || root.dealias <:< TypeRepr.of[NamedTuple.AnyNamedTuple]

    if (!isNamedTuple && root.dealias <:< TypeRepr.of[Tuple]) {
      fail(
        s"Cannot derive SchemaOf[${root.show}]: a tuple is written by uPickle as a JSON array of mixed types, " +
          "which llm4s-core's schema model cannot express. Use a case class with named fields."
      )
    }

    // A named tuple, `(a: Int, b: String)`, has a product Mirror whose labels are its names, but no case class
    // symbol to read annotations from: it is described by the `SchemaOf.namedTuple` given, never by `derived`.
    if (isNamedTuple && !namedTupleAllowed) {
      fail(
        s"Cannot derive SchemaOf[${root.show}]: a named tuple is not derived. Its schema is SchemaOf's own given: " +
          "summon SchemaOf[(a: Int, b: String)] directly, and import org.llm4s.schema.namedtuples.given for its " +
          "ReadWriter."
      )
    }

    // The definitions being expanded: the `given` (or `derived$SchemaOf`) whose right-hand side this is.
    val enclosing: Set[Symbol] =
      Iterator.iterate(Symbol.spliceOwner)(_.owner).takeWhile(s => !s.isNoSymbol && s != defn.RootClass).toSet

    // A type is taken as described when a `given SchemaOf` of it is in scope that was written by hand: not one
    // that `derives SchemaOf` generated (it is derived the same way, so the walk goes on into it and finds
    // recursion through it), and not the one being defined, which would otherwise vouch for itself.
    def describedByAGiven(t: TypeRepr): Boolean =
      Implicits.search(TypeRepr.of[SchemaOf].appliedTo(t)) match {
        case found: ImplicitSearchSuccess =>
          val sym = found.tree.symbol
          !sym.isNoSymbol && !sym.name.startsWith("derived$") && !enclosing.contains(sym) &&
          sym.owner != TypeRepr.of[SchemaOf.type].typeSymbol
        case _ => false
      }

    // Types already walked to the end without a problem: walking them again would find nothing new, and without
    // this a type reached along many paths is walked once per path, which grows exponentially with the depth.
    val checked = scala.collection.mutable.ListBuffer.empty[TypeRepr]

    // `path` holds the case class types being walked, outermost last. Recursion is the same *type* again
    // (`Tree` inside `Tree`, `Node[Int]` inside `Node[Int]`), not the same class: `Box[Box[Int]]` nests `Box`
    // twice and is finite. A class that keeps reappearing with ever larger type arguments
    // (`case class W[A](next: Option[W[List[A]]])`) never repeats a type, so the walk also stops once one class
    // is nested `maxSameClassDepth` deep, which bounds the walk for every input.
    def walk(tpe: TypeRepr, path: List[TypeRepr]): Unit = {
      val t   = tpe.dealias
      val sym = t.typeSymbol
      t match {
        // List[Tree], Option[Tree] and the like: the type arguments are what matter
        case AppliedType(_, args) if sym.fullName.startsWith("scala.") => args.foreach(walk(_, path))
        case _ if checked.exists(_ =:= t)                              => ()
        case _ if path.nonEmpty && describedByAGiven(t)                => ()
        case _ =>
          if (path.exists(_ =:= t) || path.count(_.typeSymbol == sym) >= maxSameClassDepth) {
            recursive(sym.name)
          } else if (sym.flags.is(Flags.Case) && sym.isClassDef) {
            sym.caseFields.foreach(field => walk(t.memberType(field), t :: path))
          } else if (sym.flags.is(Flags.Sealed)) {
            // A singleton is written as its tag; a case with fields as an object, walked like any case class,
            // with the sum on the path so that a case holding the sum again is found to be recursive.
            sym.children.filterNot(isSingleton).foreach { child =>
              if (!(child.flags.is(Flags.Case) && child.isClassDef)) {
                fail(
                  s"Cannot derive SchemaOf[${root.show}]: ${child.name} of ${sym.name} is itself a sealed " +
                    "hierarchy. uPickle writes a nested hierarchy's cases under their own tags, which the derived " +
                    "schema does not describe: list the cases directly under one sealed trait or enum."
                )
              } else if (child.primaryConstructor.paramSymss.flatten.exists(_.isType)) {
                fail(
                  s"Cannot derive SchemaOf[${root.show}]: ${child.name} of ${sym.name} is generic. A case of a sum " +
                    "type with fields must have no type parameters, so that its fields have one schema."
                )
              } else {
                val caseType = child.typeRef
                child.caseFields.foreach(field => walk(caseType.memberType(field), caseType :: t :: path))
              }
            }
          }
          checked += t
      }
    }

    walk(root, Nil)
    '{ () }
  }
}
