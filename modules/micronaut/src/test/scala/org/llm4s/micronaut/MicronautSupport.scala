package org.llm4s.micronaut

import io.micronaut.context.ApplicationContext
import io.micronaut.context.env.{ MapPropertySource, PropertySource }
import org.llm4s.javaapi.JLlmClient

import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Application contexts that see only the properties a spec gives them, not the machine's environment. */
private[micronaut] trait MicronautSupport {

  /** The properties of section `name`, answered by `stub`. */
  def section(name: String, model: String, stub: StubModel): Map[String, String] = Map(
    s"llm4s.providers.$name.provider" -> "ollama",
    s"llm4s.providers.$name.model"    -> model,
    s"llm4s.providers.$name.base-url" -> stub.url
  )

  def withContext[A](
    properties: Map[String, String],
    singletons: Seq[AnyRef] = Nil,
    sources: Seq[PropertySource] = Nil
  )(body: ApplicationContext => A): A = {
    val context = ApplicationContext
      .builder()
      .deduceEnvironment(false)
      .environmentPropertySource(false)
      .properties(properties.map((k, v) => k -> (v: AnyRef)).asJava)
      .propertySources(sources*)
      .singletons(singletons*)
      .start()
    Using.resource(context)(body)
  }

  def withStub[A](stub: StubModel = new StubModel())(body: StubModel => A): A = Using.resource(stub)(body)

  def client(context: ApplicationContext): JLlmClient = context.getBean(classOf[JLlmClient])

  /** The messages of `error` and of everything that caused it. */
  def messages(error: Throwable): String =
    Iterator.iterate(error)(_.getCause).takeWhile(_ != null).map(_.getMessage).mkString(" | ")

  /** A configuration file's properties: Micronaut reads files before the environment and the system properties. */
  def file(properties: (String, String)*): PropertySource = source("a-file", properties, -300)

  /** The process environment, with its variables' names as an operating system has them. */
  def environment(variables: (String, String)*): PropertySource =
    source("the-environment", variables, -200, PropertySource.PropertyConvention.ENVIRONMENT_VARIABLE)

  private def source(
    name: String,
    values: Seq[(String, String)],
    order: Int,
    convention: PropertySource.PropertyConvention = PropertySource.PropertyConvention.JAVA_PROPERTIES
  ): PropertySource =
    new MapPropertySource(name, values.map((k, v) => k -> (v: AnyRef)).toMap.asJava) {
      override def getOrder: Int                                    = order
      override def getConvention: PropertySource.PropertyConvention = convention
    }
}
