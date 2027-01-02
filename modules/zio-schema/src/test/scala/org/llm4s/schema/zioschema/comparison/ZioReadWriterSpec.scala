package org.llm4s.schema.zioschema.comparison

import org.llm4s.schema.zioschema
import org.llm4s.schema.zioschema.comparison.ZioFixtures.*
import org.scalatest.Assertion
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.{ read, write, ReadWriter }
import zio.NonEmptyChunk
import zio.schema.{ DeriveSchema, Schema }

import java.time.{ Duration, Instant, LocalDate }
import java.util.UUID

/** The JSON a `zio.schema.Schema` reads and writes, against uPickle's derived `ReadWriter` of the same type. */
class ZioReadWriterSpec extends AnyFlatSpec with Matchers {

  /** Written alike, and each reads what the other wrote. */
  private def sameAsDerived[A](values: A*)(using schema: Schema[A], derived: ReadWriter[A]): Assertion = {
    val ours = zioschema.zioReadWriter[A]
    values.foreach { value =>
      val json = write(value)(using derived)
      write(value)(using ours) shouldBe json
      read[A](json)(using ours) shouldBe value
    }
    values should not be empty
  }

  private def readZio[A](json: String)(using Schema[A]): A = read[A](json)(using zioschema.zioReadWriter[A])

  private def writeZio[A](value: A)(using Schema[A]): String = write(value)(using zioschema.zioReadWriter[A])

  /** The messages of a failed read, from the outside in. */
  private def messages(read: => Any): String =
    Iterator
      .iterate[Throwable](intercept[Exception](read))(_.getCause)
      .takeWhile(_ != null)
      .map(_.getMessage)
      .mkString(" | ")

  private def failure[A](json: String)(using Schema[A]): String =
    messages(read[A](json, trace = true)(using zioschema.zioReadWriter[A]))

  private val address = Address("1 High Street", "Leeds", Some("LS1 1AA"))

  private val order = Order(
    id = 9007199254740993L,
    customer = "Ada",
    address = address,
    billing = None,
    priority = Priority.High,
    payment = Payment.Card("4111", None),
    lines = List(Line("kettle", 2, List("blue", "gift")), Line("cup", 1, Nil)),
    tags = Set("new"),
    paid = true
  )

  "zioReadWriter" should "read and write a record as uPickle does" in {
    sameAsDerived(address, address.copy(postcode = None))
  }

  it should "read and write every scalar as uPickle does" in {
    sameAsDerived(
      Scalars(
        "text \"quoted\"",
        Int.MinValue,
        Long.MaxValue,
        1.5,
        0.25f,
        flag = true,
        BigDecimal("12345678901234567890.123456789"),
        BigInt("123456789012345678901234567890"),
        UUID.fromString("7b1f4c1e-3a52-4f0e-9a51-0c3f3f6b8a10")
      )
    )
  }

  it should "read and write enums and sums as uPickle does" in {
    sameAsDerived(Priority.values.toSeq*)
    sameAsDerived[Payment](Payment.Card("4111", Some("12/28")), Payment.Transfer("GB00", 0.5), Payment.Cash)
    sameAsDerived[Shape](Shape.Circle(1.5), Shape.Box(1, 2), Shape.Point)
  }

  it should "read and write collections and nested types as uPickle does" in {
    sameAsDerived(
      Collections(List(1, 2), Vector(address), Set("a", "b"), List(List("x"), Nil), List(Shape.Point, Shape.Circle(2))),
      Collections(Nil, Vector.empty, Set.empty, Nil, Nil)
    )
    sameAsDerived(order, order.copy(billing = Some(address), payment = Payment.Cash))
  }

  it should "read and write a record of more than 22 fields as uPickle does" in {
    sameAsDerived(
      Wide(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, Some("last"))
    )
  }

  it should "use zio-schema's field, case and discriminator names, as uPickle uses its keys" in {
    sameAsDerived(Review("Great", 5))
    sameAsDerived[Event](Event.SignedUp("Ada"), Event.Closed)
    writeZio[Event](Event.SignedUp("Ada")) shouldBe """{"kind":"signed_up","name":"Ada"}"""
  }

  it should "fill in and leave out defaults as uPickle does" in {
    sameAsDerived(Defaults("a"), Defaults("a", 5, None))
    readZio[Defaults]("""{"name":"a"}""") shouldBe Defaults("a")
  }

  it should "read an absent Option as None, as llm4s reads a named tuple" in {
    val json = """{"street":"1 High Street","city":"Leeds"}"""
    readZio[Address](json) shouldBe address.copy(postcode = None)
    // a derived ReadWriter needs a default for it
    messages(read[Address](json)) should include("postcode")
  }

  it should "take the first value of a field given twice, as uPickle does" in {
    val json = """{"street":"1 High Street","street":"2 Low Road","city":"Leeds","postcode":null}"""
    readZio[Address](json) shouldBe address.copy(postcode = None)
    read[Address](json) shouldBe address.copy(postcode = None)
  }

  it should "refuse null for a value that is not an Option, wherever it stands" in {
    failure[Address]("""{"street":null,"city":"Leeds","postcode":null}""") should (include("street").and(
      include("null")
    ))
    failure[Line]("""{"sku":"cup","quantity":null,"notes":[]}""") should include("quantity")
    failure[Line]("""{"sku":"cup","quantity":1,"notes":[null]}""") should include("notes")
    failure[Order](write(order).replace(write(address), "null")) should include("address")
    failure[WithMap]("""{"scores":{"a":null}}""") should include("scores")
    failure[Address]("null") should include("null")
    failure[NestedOption]("""{"value":null}""") should include("NestedOption.value")
  }

  it should "refuse a number its type cannot hold, and not round it or wrap it round" in {
    def quantity(n: String): String = s"""{"sku":"cup","quantity":$n,"notes":[]}"""
    List("3000000000", "-2147483649", "4294967298", "2.5", "1e400", "\"many\"").foreach { n =>
      withClue(s"$n: ")(failure[Line](quantity(n)) should (include("quantity").and(include("whole number"))))
    }
    List("2", "2.0", "0.2e1", "\"2\"").foreach(n => readZio[Line](quantity(n)).quantity shouldBe 2)
    readZio[Line](quantity("-2147483648")).quantity shouldBe Int.MinValue
    failure[Small]("""{"short":40000,"byte":1,"positive":1}""") should include("short")
    failure[Small]("""{"short":1,"byte":128,"positive":1}""") should include("byte")

    val long = Schema[Long]
    List("9223372036854775807", "\"9223372036854775807\"").foreach(n =>
      readZio[Long](n)(using long) shouldBe Long.MaxValue
    )
    failure[Long]("9223372036854775808")(using long) should include("whole number")
    // from a parsed `ujson.Value`, as a tool's arguments are
    readZio[Long]("9007199254740993")(using long) shouldBe 9007199254740993L
    read[Int](ujson.Num(7))(using zioschema.zioReadWriter[Int](using Schema[Int])) shouldBe 7
    intercept[Exception](read[Int](ujson.Num(7.5))(using zioschema.zioReadWriter[Int](using Schema[Int])))
  }

  it should "not let a number that wraps round pass a validation" in {
    val good = writeZio(Booking("Ada", 3, 99.5, "GBP", 7L, 36, None))
    failure[Booking](good.replace("\"nights\":3", "\"nights\":4294967299")) should include("nights")
  }

  it should "find the discriminator wherever it stands, and ignore a field it does not know" in {
    readZio[Payment]("""{"iban":"GB00","extra":[1,{"a":2}],"fee":0.5,"$type":"Transfer"}""") shouldBe
      Payment.Transfer("GB00", 0.5)
  }

  it should "name every missing field" in {
    failure[Address]("""{"postcode":null}""") should (include("street").and(include("city")))
  }

  it should "name the path of a value of the wrong type" in {
    failure[Order](write(order).replace("\"quantity\":2", "\"quantity\":\"two\"")) should include("quantity")
  }

  it should "refuse a case it does not know" in {
    failure[Priority]("\"Urgent\"") should include("Urgent")
    failure[Payment]("""{"$type":"Cheque"}""") should include("Cheque")
  }

  it should "check a field's validation, naming the field and the bound" in {
    val good = Booking("Ada", 3, 99.5, "GBP", 7L, 36, Some(2))
    readZio[Booking](writeZio(good)) shouldBe good
    readZio[Booking](writeZio(good.copy(children = None))) shouldBe good.copy(children = None)

    def broken(booking: Booking): String = failure[Booking](writeZio(booking))
    broken(good.copy(nights = 15)) should (include("nights").and(include("at least 1 and at most 14")))
    broken(good.copy(guest = "")) should (include("guest").and(include("at least 1 character")))
    broken(good.copy(price = 0)) should (include("price").and(include("greater than 0")))
    broken(good.copy(currency = "GB")) should (include("currency").and(include("match")))
    broken(good.copy(age = 17)) should (include("age").and(include("at least 18")))
    broken(good.copy(children = Some(5))) should (include("children").and(include("less than 5")))
    failure[Booking](writeZio(good).replace("\"Ada\"", "null")) should include("guest")
  }

  it should "check a validation that JSON Schema cannot express" in {
    readZio[EitherLength]("""{"code":"a"}""") shouldBe EitherLength("a")
    failure[EitherLength]("""{"code":"abc"}""") should include("code")
    failure[DecimalBound]("""{"total":"-1"}""") should include("total")
  }

  it should "read a transformed type, and report why a value was refused" in {
    val contact = Contact(Email("ada@example.org"), None)
    writeZio(contact) shouldBe """{"email":"ada@example.org","backup":null}"""
    readZio[Contact](writeZio(contact)) shouldBe contact
    failure[Contact]("""{"email":"ada","backup":null}""") should include("ada is not an e-mail address")
  }

  it should "read and write dates and times as ISO-8601 text" in {
    val dates = Dates(LocalDate.of(2027, 1, 31), Instant.parse("2027-01-31T10:15:30Z"), Duration.ofMinutes(90))
    writeZio(dates) shouldBe """{"day":"2027-01-31","at":"2027-01-31T10:15:30Z","lasts":"PT1H30M"}"""
    readZio[Dates](writeZio(dates)) shouldBe dates
    failure[Dates]("""{"day":"31/01/2027","at":"2027-01-31T10:15:30Z","lasts":"PT1H"}""") should include("31/01/2027")
  }

  it should "read and write a Short and a Byte" in {
    readZio[Small](writeZio(Small(-3, 4, 5))) shouldBe Small(-3, 4, 5)
  }

  it should "leave out a transient field and read its default" in {
    writeZio(Session("ada", "token")) shouldBe """{"user":"ada"}"""
    readZio[Session]("""{"user":"ada","token":"stolen"}""") shouldBe Session("ada")
  }

  it should "refuse to read or write a transient case" in {
    failure[Visible]("""{"$type":"Hidden","name":"a"}""") should include("Hidden")
    intercept[IllegalStateException](writeZio[Visible](Visible.Hidden("a")))
    writeZio[Visible](Visible.Shown("a")) shouldBe """{"$type":"Shown","name":"a"}"""
  }

  it should "refuse a field it does not know under @rejectExtraFields" in {
    readZio[Closed]("""{"name":"a"}""") shouldBe Closed("a")
    failure[Closed]("""{"name":"a","more":1}""") should include("more")
  }

  it should "not take the discriminator for a field it does not know, wherever it stands" in {
    readZio[Command]("""{"$type":"Stop","reason":"done"}""") shouldBe Command.Stop("done")
    readZio[Command]("""{"reason":"done","$type":"Stop"}""") shouldBe Command.Stop("done")
    failure[Command]("""{"reason":"done","$type":"Stop","more":1}""") should include("more")
  }

  it should "refuse an empty array for a non-empty collection" in {
    readZio[Group]("""{"members":["a"]}""") shouldBe Group(NonEmptyChunk("a"))
    writeZio(Group(NonEmptyChunk("a"))) shouldBe """{"members":["a"]}"""
    failure[Group]("""{"members":[]}""") should include("members")
  }

  it should "read and write a recursive type, a Map, an Either and a tuple, which only the schema refuses" in {
    final case class Derived(scores: Map[String, Int]) derives ReadWriter
    val tree = Node(1, List(Node(2, Nil), Node(3, List(Node(4, Nil)))))
    readZio[Node](writeZio(tree)) shouldBe tree
    writeZio(WithMap(Map("a" -> 1))) shouldBe write(Derived(Map("a" -> 1)))
    readZio[WithMap]("""{"scores":{"a":1}}""") shouldBe WithMap(Map("a" -> 1))
    readZio[WithEither](writeZio(WithEither(Right(1)))) shouldBe WithEither(Right(1))
    readZio[WithTuple](writeZio(WithTuple(("a", 1)))) shouldBe WithTuple(("a", 1))
  }

  it should "say why it cannot read or write a type with no JSON form" in {
    failure[WithZone]("""{"zone":"UTC"}""") should include("WithZone.zone")
    intercept[IllegalStateException](writeZio(WithZone(java.time.ZoneId.of("UTC")))).getMessage should
      include("WithZone.zone")
    failure[NestedOption]("""{"value":1}""") should include("NestedOption.value")
    failure[Renamed]("\"first\"") should include("@caseName")
  }

  it should "be built without reading the schemas of its fields" in {
    // as a given that refers to another still being initialised needs
    lazy val inner: Schema[Address] = Schema.defer(fail("the field's schema was read"))
    final case class Holder(address: Address)
    val holder = {
      given Schema[Address] = inner
      DeriveSchema.gen[Holder]
    }
    noException should be thrownBy zioschema.zioReadWriter[Holder](using holder)
    noException should be thrownBy zioschema.zioSchemaOf[Holder](using holder)
  }
}
