package org.llm4s.schema.zioschema.internal

import upickle.core.{ Abort, NoOpVisitor, ObjVisitor, StringVisitor, Visitor }
import upickle.default.{ readwriter, CaseClassReader, CaseClassWriter, ReadWriter, Reader, Writer }
import zio.Chunk
import zio.Unsafe
import zio.schema.Schema
import zio.schema.annotation.{ fieldDefaultValue, rejectExtraFields }

/**
 * The uPickle `ReadWriter` of a zio-schema `Schema`. A `Schema` is a value, whose parts have no static type here, so
 * everything is read and written as `Any` and [[readWriter]] casts the result.
 */
private[zioschema] object ZioReadWriters {

  def readWriter[A](schema: Schema[A]): ReadWriter[A] =
    value(schema, Shapes.nameOf(schema)).asInstanceOf[ReadWriter[A]]

  /** The `ReadWriter` of `schema`, which reads `null` only for an `Option`: uPickle's own would pass it on as a value. */
  private def value(schema: Schema[?], where: String): ReadWriter[Any] = {
    val readWriter = of(schema, where)
    if (Shapes.isOptional(schema)) readWriter
    else
      ReadWriter.join(using
        new Reader.Delegate[Any, Any](readWriter) {
          override def visitNull(index: Int): Any = throw Abort("expected a value, got null")
        },
        readWriter
      )
  }

  private def of(schema: Schema[?], where: String): ReadWriter[Any] = Shapes.resolve(schema) match {
    case s: Schema.Primitive[?] =>
      Scalars.find(s.standardType).fold(refused(where, Shapes.unsupported(s)))(s => erased(s.readWriter))
    case s: Schema.Optional[?] =>
      if (Shapes.isOptional(s.schema)) refused(where, Shapes.NestedOption)
      else option(using of(s.schema, where))
    case s: Schema.Sequence[c, e, ?] =>
      list(value(s.elementSchema, where))(
        values => s.fromChunk(values.asInstanceOf[Chunk[e]]),
        all => s.toChunk(all.asInstanceOf[c])
      )
    case s: Schema.Set[?] =>
      list(value(s.elementSchema, where))(_.toSet, all => Chunk.fromIterable(all.asInstanceOf[Set[Any]]))
    case s: Schema.NonEmptySequence[c, e, ?] =>
      list(value(s.elementSchema, where))(
        values =>
          s.fromChunkOption(values.asInstanceOf[Chunk[e]]).getOrElse(throw Abort("expected at least one element")),
        all => s.toChunk(all.asInstanceOf[c])
      )
    case s: Schema.Transform[a, b, ?] =>
      of(s.schema, where).bimap[Any](
        value => s.g(value.asInstanceOf[b]).fold(reason => notWritten(where, reason), identity),
        value => s.f(value.asInstanceOf[a]).fold(reason => throw Abort(reason), identity)
      )
    case s: Schema.Record[?] =>
      val codec = new RecordCodec(s.asInstanceOf[Schema.Record[Any]])
      ReadWriter.join(using codec.reader, codec.writer)
    case s: Schema.Enum[?] => Shapes.sum(s).fold(refused(where, _), sum(_, where))
    case s: Schema.Map[?, ?] =>
      erased(map(using of(s.keySchema, where), value(s.valueSchema, where)))
    case s: Schema.Either[?, ?] => erased(either(using value(s.left, where), value(s.right, where)))
    case s: Schema.Tuple2[?, ?] => erased(tuple(using value(s.left, where), value(s.right, where)))
    case s                      => refused(where, Shapes.unsupported(s))
  }

  private def erased(readWriter: ReadWriter[?]): ReadWriter[Any] = readWriter.asInstanceOf[ReadWriter[Any]]

  // uPickle's own instances, so that these are written exactly as it writes them
  private def option(using ReadWriter[Any]): ReadWriter[Any]                 = erased(readwriter[Option[Any]])
  private def map[K: ReadWriter, V: ReadWriter]: ReadWriter[Map[K, V]]       = readwriter[Map[K, V]]
  private def either[L: ReadWriter, R: ReadWriter]: ReadWriter[Either[L, R]] = readwriter[Either[L, R]]
  private def tuple[L: ReadWriter, R: ReadWriter]: ReadWriter[(L, R)]        = readwriter[(L, R)]

  private def list(
    element: ReadWriter[Any]
  )(from: Chunk[Any] => Any, to: Any => Chunk[?]): ReadWriter[Any] = {
    given ReadWriter[Any] = element
    readwriter[List[Any]].bimap[Any](all => to(all).toList, values => from(Chunk.fromIterable(values)))
  }

  private def notWritten(where: String, reason: String): Nothing =
    throw new IllegalStateException(s"$where cannot be written as JSON: $reason")

  /** Fails whatever it is given, so that a type's `ReadWriter` can be made and the schema be what reports it. */
  private def refused(where: String, reason: String): ReadWriter[Any] = ReadWriter.join(using
    new upickle.default.SimpleReader[Any] {
      def expectedMsg: String                 = s"$where cannot be read from JSON: $reason"
      override def visitNull(index: Int): Any = throw Abort(expectedMsg)
    },
    new Writer[Any] {
      def write0[R](out: Visitor[?, R], value: Any): R = notWritten(where, reason)
    }
  )

  // ---- Sums: a case without fields is its tag, a string, and any other an object whose discriminator holds the tag

  private def sum(sum: Shapes.Sum, where: String): ReadWriter[Any] = {
    val cases = sum.cases.map(c => c -> c.content.toOption.map(new RecordCodec(_)))
    val readers = cases.map { case (c, record) =>
      val reader = record.fold[Reader[Any]](new upickle.default.SingletonReader[Any](c.content.merge))(_.reader)
      upickle.default.annotate(reader, sum.discriminator, c.tag, c.tag)
    }
    ReadWriter.join(using
      Reader.merge[Any](sum.discriminator, readers*),
      new Writer[Any] {
        def write0[R](out: Visitor[?, R], value: Any): R = cases.find(_._1.holds(value)) match {
          case Some((c, Some(record))) =>
            val ctx = out.visitObject(record.writer.length(value) + 1, jsonableKeys = true, -1)
            record.writer.writeSnippetMappedName[R, String](ctx, sum.discriminator, readwriter[String], c.tag)
            record.writer.writeToObject(ctx, value)
            ctx.visitEnd(-1)
          case Some((c, None)) => out.visitString(c.tag, -1)
          case None            => notWritten(where, s"$value is of a case that is left out")
        }
      }
    )
  }

  // ---- Records

  /** Reads and writes the fields of `record`, whose schemas are looked at on first use: it may refer to itself. */
  final private class RecordCodec(record: Schema.Record[Any]) {

    private lazy val fields: Vector[FieldCodec] =
      record.fields.toVector.map(f => new FieldCodec(f.asInstanceOf[Schema.Field[Any, Any]], record.id.name))

    private lazy val written: Vector[FieldCodec] = fields.filterNot(_.transient)

    private lazy val positions: Map[String, Int] =
      fields.zipWithIndex.collect { case (field, i) if !field.transient => field.name -> i }.toMap

    private val rejectsUnknown = record.annotations.exists(_.isInstanceOf[rejectExtraFields])

    val reader: Reader[Any] = new CaseClassReader[Any] {
      override def visitObject(length: Int, jsonableKeys: Boolean, index: Int): ObjVisitor[Any, Any] =
        new ObjVisitor[Any, Any] {
          private val values  = scala.collection.mutable.Map.empty[Int, Any]
          private var current = -1

          def visitKey(index: Int): Visitor[?, ?] = StringVisitor

          def visitKeyValue(key: Any): Unit = {
            current = positions.getOrElse(key.toString, -1)
            if (current < 0 && rejectsUnknown) throw Abort(s"unknown field: $key")
          }

          def subVisitor: Visitor[?, ?] = if (current < 0) NoOpVisitor else fields(current).reader

          // of a field given twice the first counts, as in uPickle
          def visitValue(value: Any, index: Int): Unit =
            if (current >= 0 && !values.contains(current)) values(current) = value

          def visitEnd(index: Int): Any = construct(values)
        }
    }

    private def construct(values: collection.Map[Int, Any]): Any = {
      val all     = fields.zipWithIndex.map { case (field, i) => values.get(i).orElse(field.absent) }
      val missing = fields.zip(all).collect { case (field, None) => field.name }
      if (missing.nonEmpty) throw Abort(s"missing keys in dictionary: ${missing.mkString(", ")}")
      Unsafe
        .unsafely(record.construct(Chunk.fromIterable(all.flatten)))
        .fold(reason => throw Abort(reason), identity)
    }

    val writer: CaseClassWriter[Any] = new CaseClassWriter[Any] {
      def length(value: Any): Int = present(value).size

      def writeToObject[R](ctx: ObjVisitor[?, R], value: Any): Unit =
        present(value).foreach { case (field, content) =>
          writeSnippetMappedName[R, Any](ctx, field.name, field.readWriter, content)
        }
    }

    // a field that holds its default is left out, as uPickle leaves it out
    private def present(value: Any): Vector[(FieldCodec, Any)] =
      written.map(field => field -> field.get(value)).filterNot { case (field, content) => field.holdsDefault(content) }
  }

  final private class FieldCodec(field: Schema.Field[Any, Any], owner: String) {

    val name: String       = field.fieldName
    val transient: Boolean = field.transient

    private val default: Option[Any] = field.annotations.collectFirst { case fieldDefaultValue(value) => value }

    lazy val readWriter: ReadWriter[Any] = value(field.schema, s"$owner.$name")

    lazy val reader: Reader[Any] = Bounds.of(field.validation.bool) match {
      case Right(Bounds.Unbounded) => readWriter
      case bounds                  => readWriter.mapNulls(checked(_, bounds.toOption))
    }

    def get(record: Any): Any = field.get(record)

    def holdsDefault(value: Any): Boolean = default.contains(value)

    /** The value of the field when the JSON has none, if it may be left out. */
    def absent: Option[Any] =
      default.orElse(Option.when(Shapes.isOptional(field.schema))(reader.visitNull(-1)))

    private def checked(value: Any, bounds: Option[Bounds]): Any =
      field.validation.validate(value) match {
        case Right(_) => value
        case Left(errors) =>
          val shown = value match {
            case Some(inner) => inner
            case other       => other
          }
          throw Abort(bounds.fold(errors.map(_.message).mkString("; "))(b => s"$shown must be ${b.describe}"))
      }
  }
}
