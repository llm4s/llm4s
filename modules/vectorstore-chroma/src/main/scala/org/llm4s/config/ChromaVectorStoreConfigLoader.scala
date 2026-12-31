// scalafix:off DisableSyntax.NoPureConfigDefault
package org.llm4s.config

import org.llm4s.error.ConfigurationError
import org.llm4s.security.Secret
import org.llm4s.types.Result
import org.llm4s.vectorstore.chroma.{ ChromaConfig, ChromaDistanceMetric }
import pureconfig.{ ConfigReader => PureConfigReader, ConfigSource }

import scala.concurrent.duration.FiniteDuration

/**
 * Loads the `llm4s.vectorstore.chroma` block into a [[org.llm4s.vectorstore.chroma.ChromaConfig]].
 *
 * `llm4s-vectorstore-chroma`'s `reference.conf` binds `CHROMA_URL`, `CHROMA_TENANT`, `CHROMA_DATABASE`,
 * `CHROMA_COLLECTION`, and `CHROMA_AUTH_TOKEN`. Every setting has a default, so with none set this targets a local
 * Chroma server at `http://localhost:8000` with `default_tenant` and `default_database`. Blank strings count as unset.
 *
 * {{{
 * for
 *   config <- ChromaVectorStoreConfigLoader.default()
 *   store  <- ChromaVectorStore(config)
 * yield store
 * }}}
 */
object ChromaVectorStoreConfigLoader {

  private val Section = "llm4s.vectorstore.chroma"

  final private case class Settings(
    baseUrl: Option[String],
    tenant: Option[String],
    database: Option[String],
    collection: Option[String],
    authToken: Option[String],
    distanceMetric: Option[String],
    dimensions: Option[Int],
    timeout: Option[FiniteDuration]
  )

  implicit private val settingsReader: PureConfigReader[Settings] =
    PureConfigReader.forProduct8(
      "baseUrl",
      "tenant",
      "database",
      "collection",
      "authToken",
      "distanceMetric",
      "dimensions",
      "timeout"
    )(Settings.apply)

  /**
   * Reads `llm4s.vectorstore.chroma` from `source` and validates the result.
   *
   * @return the config, or a [[org.llm4s.error.ConfigurationError]] for an unreadable block, unknown `distanceMetric`, or a setting
   *         [[org.llm4s.vectorstore.chroma.ChromaConfig#validate]] refuses
   */
  def load(source: ConfigSource): Result[ChromaConfig] = {
    val at = source.at(Section)
    val settings: Result[Settings] =
      if (at.value().isLeft) Right(Settings(None, None, None, None, None, None, None, None))
      else
        at.load[Settings]
          .left
          .map(failures => ConfigurationError(s"Failed to read $Section: ${failures.prettyPrint()}"))

    for {
      s <- settings
      metric <- nonEmpty(s.distanceMetric) match {
        case None => Right(ChromaDistanceMetric.Cosine)
        case Some(name) =>
          ChromaDistanceMetric
            .fromString(name)
            .toRight(
              ConfigurationError(
                s"$Section.distanceMetric '$name' is not one of " +
                  ChromaDistanceMetric.values.map(_.wireName).mkString(", ")
              )
            )
      }
      config <- ChromaConfig(
        baseUrl = nonEmpty(s.baseUrl).getOrElse(ChromaConfig.DefaultBaseUrl),
        tenant = nonEmpty(s.tenant).getOrElse(ChromaConfig.DefaultTenant),
        database = nonEmpty(s.database).getOrElse(ChromaConfig.DefaultDatabase),
        collection = nonEmpty(s.collection).getOrElse(ChromaConfig.DefaultCollection),
        authToken = nonEmpty(s.authToken).map(Secret(_)),
        distanceMetric = metric,
        dimensions = s.dimensions,
        timeout = s.timeout.getOrElse(ChromaConfig.DefaultTimeout)
      ).validate.left.map(e => ConfigurationError(s"$Section: ${e.message}"))
    } yield config
  }

  /** [[load]] against the current environment: system properties, `application.conf`, and every `reference.conf`. */
  def default(): Result[ChromaConfig] = load(ConfigSource.default)

  private def nonEmpty(value: Option[String]): Option[String] = value.map(_.trim).filter(_.nonEmpty)
}
