package org.llm4s.schema

import upickle.default.ReadWriter
import upickle.implicits.key

// Sealed traits whose cases are not all declared in one place, each with the `ReadWriter` uPickle derives for it.
// uPickle then writes a case with the part of its path that tells it from the others, not with its name alone.
// They are top level on purpose: where a case is declared is what these fixtures are about.

/** One case in the companion, one beside the trait. */
sealed trait Outline derives SchemaOf, ReadWriter
object Outline {
  case class Round(radius: Int) extends Outline
}
case class Boxed(side: Int) extends Outline

/** Cases grouped in objects, two of them with the same name, one renamed. */
sealed trait Notice derives SchemaOf, ReadWriter
object Notice {
  object Order {
    @description("An order was placed") case class Placed(id: String) extends Notice
    @description("An order failed") case class Failed(id: String)     extends Notice
  }
  object Payment {
    @description("A payment failed") case class Failed(reason: String) extends Notice
    @key("refund") case class Refunded(amount: Int)                    extends Notice
    case object Pending                                                extends Notice
  }
}

/** Every case in the companion, the usual layout: the names alone tell them apart. */
sealed trait Step derives SchemaOf, ReadWriter
object Step {
  case class Walk(metres: Int) extends Step
  case object Rest             extends Step
}

/** One case only. */
sealed trait Single derives SchemaOf, ReadWriter
object Single {
  case class Only(n: Int) extends Single
}

/** Singletons only, one in the companion and one beside the trait. */
sealed trait Grade derives SchemaOf, ReadWriter
object Grade {
  case object Low extends Grade
}
case object High extends Grade

/** A case that belongs to a second sealed trait, whose other case is declared elsewhere. */
sealed trait Readable derives SchemaOf, ReadWriter
sealed trait Printable
object Media {
  case class Book(pages: Int)  extends Readable with Printable
  case class Page(number: Int) extends Readable
}
case class Poster(width: Int) extends Printable
