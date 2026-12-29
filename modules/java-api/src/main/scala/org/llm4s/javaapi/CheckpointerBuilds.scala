package org.llm4s.javaapi

import org.llm4s.agent.graph.spi.{ CheckpointerBackends, CheckpointerSettings }
import org.llm4s.config.CheckpointerConfigLoader
import org.llm4s.error.{ ConfigurationError, ValidationError }
import org.llm4s.types.Result

import java.nio.file.Path

/**
 * Not part of the API: what [[JCheckpointers]] does with its arguments. They become the settings that
 * `llm4s.agent.checkpointer.<kind>` has in `application.conf`, and the agent module's own loader opens the store from
 * them, so this module needs neither store module and no secret reaches an error.
 */
private[javaapi] object CheckpointerBuilds {

  def sqlite(file: Path): LlmResult[JCheckpointStore] =
    open("sqlite", required("file", Option(file).map(_.toString)).map(path => Map("path" -> path)), installed)

  /** `schema` is `None` for the store's default, and `Some(null)` for a caller's `null`, which is refused. */
  def postgres(
    jdbcUrl: String,
    user: String,
    password: String,
    schema: Option[String],
    backends: => CheckpointerBackends = installed
  ): LlmResult[JCheckpointStore] =
    open(
      "postgres",
      for {
        url    <- required("jdbcUrl", Option(jdbcUrl)).flatMap(postgresUrl)
        name   <- required("user", Option(user))
        secret <- Option(password).toRight(ValidationError.required("password"))
        in <- schema.fold[Result[Map[String, String]]](Right(Map.empty))(s =>
          required("schema", Option(s)).map(value => Map("schema" -> value))
        )
      } yield in ++ Map("url" -> url, "user" -> name, "password" -> secret),
      backends
    )

  /** A password in a JDBC URL: a parameter (`password`, `sslpassword`), or user info before the host. */
  private val PasswordInUrl = "(?i)[?&;](?:ssl)?password=|^jdbc:postgresql://[^/?]*@".r

  /** `url`, unless the store would refuse it: its own checks name keys of `application.conf`, not this argument. */
  private def postgresUrl(url: String): Result[String] =
    if (!url.startsWith("jdbc:postgresql:"))
      Left(ValidationError.invalid("jdbcUrl", "must be a jdbc:postgresql://host:port/database URL"))
    else if (PasswordInUrl.findFirstIn(url).isDefined)
      Left(ValidationError.invalid("jdbcUrl", "must not carry a user or a password: pass them as user and password"))
    else Right(url)

  private def required(field: String, value: Option[String]): Result[String] =
    value.filterNot(_.isBlank).toRight(ValidationError.required(field))

  /** The store modules beside llm4s on the classpath, looked for with the loader [[ProviderModules]] uses. */
  private def installed: CheckpointerBackends = CheckpointerBackends.discover(getClass.getClassLoader)

  /** The `kind` store, opened by one of `backends`, which are looked for only once the arguments are valid. */
  def open(
    kind: String,
    settings: Result[Map[String, String]],
    backends: => CheckpointerBackends
  ): LlmResult[JCheckpointStore] =
    FacadeInternals.result(for {
      values <- settings
      found = backends
      _     <- found.find(kind).toRight(missing(kind, found))
      store <- CheckpointerConfigLoader.open(CheckpointerSettings(kind, values), found)
    } yield new JCheckpointStore(FacadeToken.INSTANCE, store))

  private def missing(kind: String, backends: CheckpointerBackends): ConfigurationError = {
    val module = s"llm4s-agent-checkpoint-$kind"
    val broken = backends.failures.map(failure => s"; $failure").mkString
    ConfigurationError(
      s"JCheckpointers.$kind needs $module, which is not on the classpath: add the dependency org.llm4s:${module}_3 " +
        s"at the same version as llm4s-java-api$broken"
    )
  }
}
