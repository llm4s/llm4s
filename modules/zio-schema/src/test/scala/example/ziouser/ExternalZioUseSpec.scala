package example.ziouser

import org.llm4s.schema.SchemaOf
import org.llm4s.schema.zioschema.given
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import upickle.default.ReadWriter
import zio.schema.{ DeriveSchema, Schema }

final case class Parcel(weight: Double, to: String)
object Parcel { given Schema[Parcel] = DeriveSchema.gen }

/** A type that derives llm4s's own instances and holds one that only has a `Schema`. */
final case class Shipment(parcel: Parcel, courier: String) derives SchemaOf, ReadWriter

/** The module used from a package outside `org.llm4s`, as user code does. */
class ExternalZioUseSpec extends AnyFlatSpec with Matchers {

  "A type with a Schema, outside org.llm4s" should "have a SchemaOf and a ReadWriter" in {
    SchemaOf[Parcel].toJsonSchema()("properties")("weight")("type") shouldBe ujson.Str("number")
    upickle.default.read[Parcel](upickle.default.write(Parcel(1.5, "Leeds"))) shouldBe Parcel(1.5, "Leeds")
  }

  it should "be a field of a type that derives SchemaOf and ReadWriter" in {
    val shipment = Shipment(Parcel(1.5, "Leeds"), "Ada")
    SchemaOf[Shipment].toJsonSchema()("properties")("parcel")("required") shouldBe ujson.Arr("weight", "to")
    upickle.default.read[Shipment](upickle.default.write(shipment)) shouldBe shipment
  }
}
