import sbt._

object Versions {
  val cats                    = "2.13.0"
  val upickle                 = "4.4.3"
  val logback                 = "1.5.34"
  val slf4j                   = "2.0.17"
  val log4j                   = "2.26.0"
  val termflow                = "0.4.0"
  val scalatest               = "3.2.20"
  val scalamock               = "7.5.5"
  val scalatestplusScalacheck = "3.2.19.0"
  val junitJupiter            = "5.12.2"
  val junitPlatform           = "1.12.2"
  // MIT. Only llm4s-testcontainers (#4495) and optional @ServiceConnection support in llm4s-spring-boot-starter.
  val testcontainers = "1.21.4"
  val reactor        = "3.8.8"
  // MIT. Test-only, llm4s-mcp: the official MCP Java SDK's client drives MCPServer as a reference client (#3200)
  val mcpJavaSdk = "2.2.0"
  // Apache-2.0. Test-only, llm4s-agent-agui: validates the mapper's events against AG-UI's published 1.0 JSON Schema
  // (draft 2020-12), copied into its test resources (#2451). 2.x, on Jackson 2.
  val jsonSchemaValidator = "2.0.8"
  // Apache-2.0. Only llm4s-schema-iron (#2294). Pinned: Iron 3.4 and later are built with Scala 3.9, whose TASTy the
  // 3.7 compiler cannot read; 3.3.x is built with Scala 3.3 LTS.
  val iron     = "3.3.2"
  val ox       = "1.0.9"
  val postgres = "42.7.11"
  val sqlite   = "3.53.2.0"
  val config   = "1.4.9"
  // NOTE: HikariCP 7.x is available but is a 2-major jump (5->6->7) with a higher
  // JDK baseline; held for separate review.
  val hikariCP   = "5.1.0"
  val pureconfig = "0.17.10"

  val openaiJava = "4.69.3"
  // MIT. Only llm4s-azure-identity (#2274); no frozen module may resolve com.azure.
  val azureIdentity = "1.18.7"
  // Apache-2.0. Only llm4s-spiffe (#4294).
  val javaSpiffe = "0.10.1"
  // The gRPC version java-spiffe is built with; llm4s-spiffe reads status codes from it, and its tests fake an agent.
  val grpc      = "1.86.0"
  val anthropic = "2.65.0"
  val jtokkit   = "1.1.0"
  val websocket = "1.6.0"
  val ujson     = "4.4.3"
  val pdfbox    = "3.0.7"
  val tika      = "3.3.1"
  val poi       = "5.5.1"
  val jsoup     = "1.22.2"
  val jna       = "5.19.1"
  val vosk      = "0.3.45"
  // Apache-2.0. Only llm4s-jlama (#2284): the pure-Java inference engine on the JDK Vector API.
  val jlama = "0.8.4"
  // Patched versions of jlama-core's transitive jinjava and guava; see Deps.jlamaJinjava.
  val jlamaJinjava = "2.7.7"
  val jlamaGuava   = "33.8.0-jre"

  // NOTE: cask 0.11.x is available but 0.x minor bumps can be breaking; held for review.
  val cask = "0.10.2"

  // cats-effect + fs2. llm4s-effect publishes both, so they are the floor its users resolve: raise them only in a
  // minor release, with a migration note (#4606). fs2 3.13.0 needs cats-effect 3.7.0 or later.
  val catsEffect = "3.7.1"
  val fs2        = "3.13.0"

  // Only llm4s-vectorstore-skunk (#4520). Skunk 1.0 needs cats-effect 3.7 and fs2 3.13.
  val skunk = "1.0.0"

  // doobie, Test scope in the unpublished samples only, for the compiled doobie snippet of docs/guide/vector-store-pgvector.md
  // (#2300). Held because RC8 takes HikariCP 6, not the 5.1.0 above.
  val doobie = "1.0.0-RC5"

  // Test frameworks other than ScalaTest, Test scope in the unpublished samples only: the tested examples of
  // docs/guide/testing-with-the-testkit.md (#2335). Built on cats-effect 3.5, which runs on the version above:
  // munit-cats-effect 2.0.0 on MUnit 1.0.0, and weaver 0.8.4, the last release under `com.disneystreaming` (from 0.9.0
  // it is `org.typelevel`; its API is the same).
  val munit           = "1.0.0"
  val munitCatsEffect = "2.0.0"
  val weaver          = "0.8.4"
  // ZIO Test for those examples: the zio that zio-json above brings onto the samples' Test classpath (2.1.26, not
  // `zio` below), since zio-test's macros must match the zio they run with.
  val zioTestSamples = "2.1.26"
  // docs/getting-started/configuration-in-code.md's ciris and zio-config examples (#2340), samples' Test scope only.
  // zio-config 4.0.8 is built on the zio 2.1.26 above.
  val ciris     = "3.7.0"
  val zioConfig = "4.0.8"

  // http4s, for the unpublished reference app in modules/examples-http (#1459) only. 0.23.30 is built on
  // cats-effect 3.5 and runs on the version above.
  val http4s = "0.23.30"

  // Tapir (Apache 2.0), for the unpublished reference app in modules/examples-http (#1459) and for llm4s-tapir
  // (#2299), whose tapir-core needs none of these. 1.11.20 is built on cats-effect 3.5 and runs on the version above;
  // its Swagger UI bundle brings tapir-openapi-docs,
  // sttp-apispec's YAML writer (circe, circe-yaml) and the swagger-ui webjar.
  val tapir = "1.11.20"
  // sttp client 3 (Apache 2.0), for llm4s-tapir: the version tapir-sttp-client 1.11.20 is built on.
  val sttpClient3 = "3.10.3"
  // sttp client 4 (Apache 2.0), for llm4s-sttp (#2341): an Llm4sHttpClient over a caller's synchronous backend.
  val sttpClient4 = "4.0.27"

  // ZIO
  val zio = "2.1.16"

  // ZIO HTTP, for the published llm4s-zio-http module (#4518) and the unpublished reference app in
  // modules/examples-http (#1459). 3.2.0 is the last release
  // built on the zio version above (3.3.0 needs 2.1.17); it brings Netty 4.1 and zio-schema, and `llm4s-zio-http`
  // publishes both, with the Netty artifacts it needs at the fixed version below.
  val zioHttp = "3.2.0"

  // Netty, for the published llm4s-zio-http module (#4518): zio-http 3.2.0 brings 4.1.119, which the dependency scan
  // reports three HIGH advisories for (GHSA-f6hv-jmp6-3vwv, GHSA-pwqr-wmgm-9rr8, GHSA-57rv-r2g8-2cj3, all fixed in
  // 4.1.133). The rest of the build already resolves 4.1.135 through the AWS SDK. `llm4s-zio-http` declares these as
  // its own dependencies rather than overriding them, so its published POM carries 4.1.135 and its users get the fixed
  // line too; an override would only fix this build.
  val nettyForZioHttp = "4.1.135.Final"

  // Apache Pekko (Apache-2.0). 1.7.1 is the latest stable line; its class files are version 52 (Java 8), apart from 39
  // classes of version 55 (Java 11) for the JDK 9+ Flow converters and fork-join pool, so it does not raise the JDK floor.
  // Built with Scala 3.3 LTS, which the 3.7.1 compiler reads. Used by `llm4s-pekko` only; a frozen module may not
  // resolve it. Never Akka: its licence is not Apache-2.0.
  val pekko = "1.7.1"

  // Play Framework 3 (Apache-2.0), for the unpublished reference app in modules/examples-http (#2339) only. 3.0.12 is
  // the latest stable release (3.1 is still a milestone); it is built with Scala 3.3 LTS on Pekko 1.0.3 and Pekko HTTP
  // 1.0.1. The module pins every Pekko artifact Play brings to `pekko` above (Pekko refuses mixed versions at startup),
  // which Pekko's binary compatibility within 1.x allows.
  val play = "3.0.12"

  // Other JSON libraries, test-only: `docs/guide/json-libraries.md` shows how to use them with llm4s and
  // `JsonLibrariesGuideSpec` (llm4s-samples, unpublished) runs those recipes. No published module depends on them.
  val circe    = "0.14.17"
  val playJson = "3.0.6"
  val zioJson  = "1.0.0" // 1.1.0 is built with Scala 3.9: its stdlib TASTy is unreadable to the 3.7.1 compiler
  // jsoniter-scala (MIT), built with Scala 3.3 LTS. Compile scope in the unpublished samples only, for
  // `org.llm4s.samples.json.JsoniterStructuredOutputExample` (#2295).
  val jsoniterScala = "2.42.2"

  // fs2-kafka (Apache-2.0), for docs/guide/kafka.md (#2297): compile scope in the unpublished samples and test scope
  // in modules/it only. 3.7.0 is built on cats-effect 3.5 and runs on the version above.
  // kafka-clients (Apache-2.0) is pinned to 3.9.1 over the 3.9.0 it brings, for CVE-2025-27817.
  val fs2Kafka     = "3.7.0"
  val kafkaClients = "3.9.1"

  // AWS SDK
  val awsSdk        = "2.46.14"
  val opentelemetry = "1.63.0"
  // The jackson-core opentelemetry-exporter-logging-otlp 1.63.0 declares: the OTLP/JSON marshaler needs it (#2948).
  val opentelemetryJackson = "2.21.3"

  // Prometheus (1.x stable)
  val prometheus = "1.8.0"

  // Micrometer (1.x). `micrometer-core` is class-file version 52 (Java 8) up to 1.17.1, so it does not
  // raise the JDK floor. Used by `llm4s-observability-micrometer` only; a frozen module may not resolve it.
  val micrometer = "1.17.1"

  // Neo4j
  // NOTE: neo4j-java-driver 6.x is available but is a major bump; held for separate
  // review alongside the existing neo4j-harness/Netty compatibility constraint.
  val neo4j = "5.27.0"

  // Jedis (MIT), the Redis client of `llm4s-vectorstore-redis` (#1470) only. Chosen over Lettuce for its footprint:
  // commons-pool2, gson, org.json and redis-authx-core besides slf4j-api, where Lettuce brings Netty and Reactor.
  val jedis = "8.0.2"

  // Spring Boot: the starter is built against the oldest supported 3.x release. CI's "Spring Boot and Spring AI (latest)"
  // job runs the starter's specs again with `-Dllm4s.springBootVersion=<latest 3.x>`, so the supported range is
  // tested at both ends; nothing else reads the property.
  val springBootBaseline = "3.3.6"
  val springBoot         = sys.props.getOrElse("llm4s.springBootVersion", springBootBaseline)
  // The Spring Framework release Spring Boot `springBootBaseline` manages: only spring-web's annotations use it.
  val springFrameworkBaseline = "6.1.15"

  // Spring Boot 4: the same artifact, compiled against Boot 3 above, also carries a Boot 4 health indicator, compiled
  // against this release's spring-boot-health. `springBootStarterBoot4` runs the starter's specs on Boot 4: on this
  // release by default, and CI's "Spring Boot and Spring AI (latest)" job again with `-Dllm4s.springBoot4Version=<latest 4.x>`.
  val springBoot4Baseline = "4.0.8"
  val springBoot4         = sys.props.getOrElse("llm4s.springBoot4Version", springBoot4Baseline)

  // Spring AI (Apache-2.0), only llm4s-spring-ai (#2278), as a provided dependency. The module is built against the
  // oldest supported 2.0.x release; CI's "Spring Boot and Spring AI (latest)" job runs its specs again with
  // `-Dllm4s.springAiVersion=<latest 2.0.x>`, so the range docs/guide/spring-ai.md states is tested at both ends.
  val springAiBaseline = "2.0.0"
  val springAi         = sys.props.getOrElse("llm4s.springAiVersion", springAiBaseline)

  // The libraries the comparative benchmarks measure llm4s against (#2288, modules/benchmarks-comparative). Pinned, and
  // printed with the results. Only the unpublished comparative projects depend on them, and those are not in the root
  // aggregate.
  val langchain4j       = "1.23.0"
  val springAiBenchmark = "2.0.2"
}

object Deps {

  // Comparative benchmarks only (#2288): never a dependency of a published module.
  val langchain4j             = "dev.langchain4j"        % "langchain4j"           % Versions.langchain4j
  val langchain4jOpenAi       = "dev.langchain4j"        % "langchain4j-open-ai"   % Versions.langchain4j
  val benchSpringAiOpenAi     = "org.springframework.ai" % "spring-ai-openai"      % Versions.springAiBenchmark
  val benchSpringAiClientChat = "org.springframework.ai" % "spring-ai-client-chat" % Versions.springAiBenchmark

  val cats         = "org.typelevel"           %% "cats-core"       % Versions.cats
  val upickle      = "com.lihaoyi"             %% "upickle"         % Versions.upickle
  val logback      = "ch.qos.logback"           % "logback-classic" % Versions.logback
  val log4jToSlf4j = "org.apache.logging.log4j" % "log4j-to-slf4j"  % Versions.log4j
  val slf4jApi     = "org.slf4j"                % "slf4j-api"       % Versions.slf4j
  val termflow     = "org.llm4s"               %% "termflow"        % Versions.termflow
  val scalatest    = "org.scalatest"           %% "scalatest"       % Versions.scalatest
  val scalamock    = "org.scalamock"           %% "scalamock"       % Versions.scalamock
  // Test-only (llm4s-mcp): the official MCP Java SDK, as a reference client for MCPServer (#3200)
  val mcpJavaSdk = "io.modelcontextprotocol.sdk" % "mcp" % Versions.mcpJavaSdk
  // Test-only (llm4s-agent-agui): JSON Schema 2020-12 validation of the AG-UI events against the published schema
  val jsonSchemaValidator     = "com.networknt"      % "json-schema-validator" % Versions.jsonSchemaValidator
  val scalatestplusScalacheck = "org.scalatestplus" %% "scalacheck-1-18"       % Versions.scalatestplusScalacheck
  // Only the annotations and assertions, so the Java guide's JUnit 5 example compiles; ScalaTest runs it (#1497)
  val junitJupiterApi = "org.junit.jupiter" % "junit-jupiter-api" % Versions.junitJupiter
  // Test-only in modules/it: runs OllamaJUnit5Example and OllamaServiceConnectionTest via JUnit Platform (#4495)
  val junitJupiterEngine    = "org.junit.jupiter"  % "junit-jupiter-engine"    % Versions.junitJupiter
  val junitPlatformLauncher = "org.junit.platform" % "junit-platform-launcher" % Versions.junitPlatform
  // Testcontainers (MIT), for llm4s-testcontainers (#4495) and optional @ServiceConnection support in the starter.
  val testcontainersCore          = "org.testcontainers" % "testcontainers" % Versions.testcontainers
  val testcontainersOllama        = "org.testcontainers" % "ollama"         % Versions.testcontainers
  val testcontainersPostgresql    = "org.testcontainers" % "postgresql"     % Versions.testcontainers
  val testcontainersQdrant        = "org.testcontainers" % "qdrant"         % Versions.testcontainers
  val testcontainersElasticsearch = "org.testcontainers" % "elasticsearch"  % Versions.testcontainers
  val testcontainersJunitJupiter  = "org.testcontainers" % "junit-jupiter"  % Versions.testcontainers
  // llm4s-reactor (#1492): the Flux adapter over the Java facade's Flow.Publisher, and StepVerifier for its specs
  val reactorCore = "io.projectreactor" % "reactor-core" % Versions.reactor
  val reactorTest = "io.projectreactor" % "reactor-test" % Versions.reactor
  // llm4s-schema-iron (#2294): JSON Schema constraints derived from Iron refinement types
  val iron       = "io.github.iltotore"    %% "iron"            % Versions.iron
  val ox         = "com.softwaremill.ox"   %% "core"            % Versions.ox
  val postgres   = "org.postgresql"         % "postgresql"      % Versions.postgres
  val sqlite     = "org.xerial"             % "sqlite-jdbc"     % Versions.sqlite
  val config     = "com.typesafe"           % "config"          % Versions.config
  val hikariCP   = "com.zaxxer"             % "HikariCP"        % Versions.hikariCP
  val pureConfig = "com.github.pureconfig" %% "pureconfig-core" % Versions.pureconfig

  val openaiJava       = "com.openai"         % "openai-java"      % Versions.openaiJava
  val azureIdentity    = "com.azure"          % "azure-identity"   % Versions.azureIdentity
  val skunk            = "org.tpolecat"      %% "skunk-core"       % Versions.skunk
  val spiffeCore       = "io.spiffe"          % "java-spiffe-core" % Versions.javaSpiffe
  val grpcApi          = "io.grpc"            % "grpc-api"         % Versions.grpc
  val grpcStub         = "io.grpc"            % "grpc-stub"        % Versions.grpc
  val grpcProtobuf     = "io.grpc"            % "grpc-protobuf"    % Versions.grpc
  val spiffeNettyLinux = "io.spiffe"          % "grpc-netty-linux" % Versions.javaSpiffe
  val anthropic        = "com.anthropic"      % "anthropic-java"   % Versions.anthropic
  val jtokkit          = "com.knuddels"       % "jtokkit"          % Versions.jtokkit
  val websocket        = "org.java-websocket" % "Java-WebSocket"   % Versions.websocket
  val ujson            = "com.lihaoyi"       %% "ujson"            % Versions.ujson
  val pdfbox           = "org.apache.pdfbox"  % "pdfbox"           % Versions.pdfbox
  val tika             = "org.apache.tika"    % "tika-core"        % Versions.tika
  // Test-only (llm4s-rag): one small Tika parser module (OpenDocument, EPUB), to prove a parser module an application
  // adds is picked up from the classpath; llm4s-rag itself ships tika-core alone (#3013)
  val tikaMiscOfficeTest = "org.apache.tika"  % "tika-parser-miscoffice-module" % Versions.tika % Test
  val poi                = "org.apache.poi"   % "poi-ooxml"                     % Versions.poi
  val jsoup              = "org.jsoup"        % "jsoup"                         % Versions.jsoup
  val jna                = "net.java.dev.jna" % "jna"                           % Versions.jna
  val vosk               = "com.alphacephei"  % "vosk"                          % Versions.vosk

  val cask = "com.lihaoyi" %% "cask" % Versions.cask

  // cats-effect + fs2
  val catsEffect = "org.typelevel" %% "cats-effect" % Versions.catsEffect
  val fs2        = "co.fs2"        %% "fs2-core"    % Versions.fs2

  // doobie (unpublished samples' Test scope only; see Versions)
  val doobieHikari = "org.tpolecat" %% "doobie-hikari" % Versions.doobie

  // http4s (unpublished modules/examples-http only; see Versions)
  val http4sEmberServer = "org.http4s" %% "http4s-ember-server" % Versions.http4s
  val http4sEmberClient = "org.http4s" %% "http4s-ember-client" % Versions.http4s
  val http4sDsl         = "org.http4s" %% "http4s-dsl"          % Versions.http4s

  // Tapir (unpublished modules/examples-http only; see Versions)
  val tapirHttp4sServer    = "com.softwaremill.sttp.tapir" %% "tapir-http4s-server"     % Versions.tapir
  val tapirSwaggerUiBundle = "com.softwaremill.sttp.tapir" %% "tapir-swagger-ui-bundle" % Versions.tapir

  // llm4s-tapir (#2299): an endpoint's inputs, schemas and codecs, and sttp client 3 to call it. The stub server
  // runs endpoints in-process, for its specs and the sample only.
  val tapirCore           = "com.softwaremill.sttp.tapir"   %% "tapir-core"             % Versions.tapir
  val tapirSttpStubServer = "com.softwaremill.sttp.tapir"   %% "tapir-sttp-stub-server" % Versions.tapir
  val sttpClient3         = "com.softwaremill.sttp.client3" %% "core"                   % Versions.sttpClient3

  // llm4s-sttp (#2341): the provider clients' transport over an sttp 4 synchronous backend.
  val sttpClient4 = "com.softwaremill.sttp.client4" %% "core" % Versions.sttpClient4

  // ZIO HTTP (llm4s-zio-http and the unpublished modules/examples-http; see Versions)
  val zioHttp = "dev.zio" %% "zio-http" % Versions.zioHttp

  /** Every Netty artifact zio-http resolves, at the version the rest of the build uses; see Versions.nettyForZioHttp. */
  val nettyForZioHttp: Seq[ModuleID] = Seq(
    "netty-buffer",
    "netty-codec",
    "netty-codec-dns",
    "netty-codec-http",
    "netty-codec-http2",
    "netty-common",
    "netty-handler",
    "netty-handler-proxy",
    "netty-resolver",
    "netty-resolver-dns",
    "netty-transport",
    "netty-transport-native-epoll",
    "netty-transport-native-kqueue",
    "netty-transport-native-unix-common"
  ).map(name => "io.netty" % name % Versions.nettyForZioHttp)

  // Play Framework (unpublished modules/examples-http only; see Versions). Guice wiring and the Pekko HTTP server,
  // without the sbt plugin: the app routes with SIRD and starts its server itself. `play-test` is Test only.
  val playGuice           = "org.playframework" %% "play-guice"             % Versions.play
  val playPekkoHttpServer = "org.playframework" %% "play-pekko-http-server" % Versions.play
  val playTest            = "org.playframework" %% "play-test"              % Versions.play
  // The Pekko artifacts Play depends on beyond `pekko-stream`, pinned to `Versions.pekko` in modules/examples-http.
  val pekkoAlignedWithPlay: Seq[ModuleID] =
    Seq(
      "pekko-actor",
      "pekko-actor-typed",
      "pekko-slf4j",
      "pekko-serialization-jackson",
      "pekko-protobuf-v3",
      "pekko-stream"
    )
      .map(name => "org.apache.pekko" %% name % Versions.pekko)

  // Other JSON libraries (test-only; see Versions). `ujson-circe` is the uPickle project's own circe bridge, built for
  // Scala 3; there is no Scala 3 build of `ujson-play`, so play-json and zio-json are reached through a string.
  val circeCore  = "io.circe"          %% "circe-core"  % Versions.circe
  val ujsonCirce = "com.lihaoyi"       %% "ujson-circe" % Versions.ujson
  val playJson   = "org.playframework" %% "play-json"   % Versions.playJson
  val zioJson    = "dev.zio"           %% "zio-json"    % Versions.zioJson
  val jsoniterScalaCore =
    "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-core" % Versions.jsoniterScala
  val jsoniterScalaMacros =
    "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % Versions.jsoniterScala

  // Kafka, unpublished samples and modules/it only (see Versions)
  val fs2Kafka     = "com.github.fd4s" %% "fs2-kafka"     % Versions.fs2Kafka
  val kafkaClients = "org.apache.kafka" % "kafka-clients" % Versions.kafkaClients

  // Test frameworks (unpublished samples' Test scope only; see Versions)
  val munit             = "org.scalameta"       %% "munit"             % Versions.munit
  val munitCatsEffect   = "org.typelevel"       %% "munit-cats-effect" % Versions.munitCatsEffect
  val weaverCats        = "com.disneystreaming" %% "weaver-cats"       % Versions.weaver
  val zioTestSamples    = "dev.zio"             %% "zio-test"          % Versions.zioTestSamples
  val zioTestSbtSamples = "dev.zio"             %% "zio-test-sbt"      % Versions.zioTestSamples
  // Configuration libraries for docs/getting-started/configuration-in-code.md (#2340), samples' Test scope only
  val ciris     = "is.cir"  %% "ciris"      % Versions.ciris
  val zioConfig = "dev.zio" %% "zio-config" % Versions.zioConfig

  // ZIO
  val zio        = "dev.zio" %% "zio"          % Versions.zio
  val zioStreams = "dev.zio" %% "zio-streams"  % Versions.zio
  val zioTest    = "dev.zio" %% "zio-test"     % Versions.zio
  val zioTestSbt = "dev.zio" %% "zio-test-sbt" % Versions.zio

  // Apache Pekko Streams
  val pekkoStream = "org.apache.pekko" %% "pekko-stream" % Versions.pekko
  // Test only: `TestSink` / `TestSource` probes and the actor testkit that `llm4s-pekko`'s specs use.
  val pekkoStreamTestkit = "org.apache.pekko" %% "pekko-stream-testkit" % Versions.pekko
  val pekkoTestkit       = "org.apache.pekko" %% "pekko-testkit"        % Versions.pekko

  // AWS SDK
  val awsS3             = "software.amazon.awssdk" % "s3"             % Versions.awsSdk
  val awsSts            = "software.amazon.awssdk" % "sts"            % Versions.awsSdk
  val awsBedrockRuntime = "software.amazon.awssdk" % "bedrockruntime" % Versions.awsSdk
  // The AWS SDK loads SSO profiles and their token refresh through these reflectively (#3127).
  val awsSso     = "software.amazon.awssdk" % "sso"     % Versions.awsSdk
  val awsSsoOidc = "software.amazon.awssdk" % "ssooidc" % Versions.awsSdk

  // Jlama: in-process inference for llm4s-jlama (#2284)
  val jlamaCore = "com.github.tjake" % "jlama-core" % Versions.jlama
  // jlama-core 0.8.4 pins jinjava 2.7.2 (sandbox bypasses GHSA-gjx9-j8f8-7j74, GHSA-m49c-g9wr-hv6v; its YAML support
  // brings snakeyaml 1.33, GHSA-mjmj-j48q-9wg2) and guava 32.0.1 (GHSA-xxph-c9ww-hj94). Declared directly so the fixed
  // versions are in llm4s-jlama's POM, not only in this build.
  val jlamaJinjava = "com.hubspot.jinjava" % "jinjava" % Versions.jlamaJinjava
  val jlamaGuava   = "com.google.guava"    % "guava"   % Versions.jlamaGuava

  val opentelemetryApi          = "io.opentelemetry" % "opentelemetry-api"           % Versions.opentelemetry
  val opentelemetrySdk          = "io.opentelemetry" % "opentelemetry-sdk"           % Versions.opentelemetry
  val opentelemetryExporterOtlp = "io.opentelemetry" % "opentelemetry-exporter-otlp" % Versions.opentelemetry
  // The file mode's OTLP/JSON encoding (#2948): TraceRequestMarshaler, which writes JSON through jackson-core.
  // otlp-common comes with exporter-otlp anyway; declared so the module does not lean on a transitive dependency.
  val opentelemetryExporterOtlpCommon =
    "io.opentelemetry" % "opentelemetry-exporter-otlp-common" % Versions.opentelemetry
  val opentelemetryJacksonCore = "com.fasterxml.jackson.core" % "jackson-core" % Versions.opentelemetryJackson
  // Prometheus metrics
  val prometheusCore = "io.prometheus" % "prometheus-metrics-core"                % Versions.prometheus
  val prometheusHttp = "io.prometheus" % "prometheus-metrics-exporter-httpserver" % Versions.prometheus

  // Micrometer metrics
  val micrometerCore = "io.micrometer" % "micrometer-core" % Versions.micrometer
  // Test only: renders a Micrometer registry as Prometheus text, to prove the series names match the ones
  // `llm4s-observability-prometheus` exposes.
  val micrometerPrometheus = "io.micrometer" % "micrometer-registry-prometheus" % Versions.micrometer

  // Neo4j
  val neo4jDriver = "org.neo4j.driver" % "neo4j-java-driver" % Versions.neo4j

  // Redis
  val jedis = "redis.clients" % "jedis" % Versions.jedis

  // Spring Boot
  val springBootAutoConfigure = "org.springframework.boot" % "spring-boot-autoconfigure" % Versions.springBoot
  val springBootActuator      = "org.springframework.boot" % "spring-boot-actuator"      % Versions.springBoot
  val springBootActuatorAutoConfigure =
    "org.springframework.boot" % "spring-boot-actuator-autoconfigure" % Versions.springBoot
  val springBootStarterTest       = "org.springframework.boot" % "spring-boot-starter-test"       % Versions.springBoot
  val springBootTestAutoConfigure = "org.springframework.boot" % "spring-boot-test-autoconfigure" % Versions.springBoot
  val springBootTestcontainers    = "org.springframework.boot" % "spring-boot-testcontainers"     % Versions.springBoot
  // Spring Boot 4's HealthIndicator, for the starter's Boot 4 indicator. Without its dependencies: the starter
  // compiles against Boot 3, and this jar's own dependencies are Boot 4's. A `*:*` exclusion rather than
  // `.intransitive()`, which a Maven POM cannot express, so sbt warned about it on every resolution (#1967).
  val springBoot4HealthApi =
    ("org.springframework.boot" % "spring-boot-health" % Versions.springBoot4Baseline).excludeAll(
      ExclusionRule("*", "*")
    )
  // spring-web's annotations (@RestController, @GetMapping, @RequestParam), for the Java migration guide's controller
  // in the starter's tests (#2282). Without its dependencies, like springBoot4HealthApi: the Spring Framework jars come
  // with the Spring Boot release under test, and the test only compiles the controller and reads its annotations.
  // The release is the Spring Framework that Spring Boot `springBootBaseline` manages. Apache-2.0.
  val springWebAnnotations =
    ("org.springframework" % "spring-web" % Versions.springFrameworkBaseline).excludeAll(ExclusionRule("*", "*"))
  // Spring MVC's SseEmitter, for the starter's SseLLM4STemplate (#2279): provided, as an MVC application has it. The
  // release is the Spring Framework that Spring Boot `springBootBaseline` manages. Apache-2.0.
  val springWebmvc = "org.springframework" % "spring-webmvc" % Versions.springFrameworkBaseline
  // Spring MVC (with a servlet container) and WebFlux as an application gets them, for the starter's streaming specs.
  val springBootWeb: Seq[ModuleID] =
    Seq("spring-boot-starter-web", "spring-boot-starter-webflux").map(n =>
      "org.springframework.boot" % n % Versions.springBoot
    )
  // The same on Spring Boot 4, which renamed the MVC starter.
  val springBoot4Web: Seq[ModuleID] =
    Seq("spring-boot-starter-webmvc", "spring-boot-starter-webflux").map(n =>
      "org.springframework.boot" % n % Versions.springBoot4
    )
  // Spring Boot 4's auto-configuration annotations, for llm4s-spring-ai's auto-configuration (#2278): Spring AI 2.0
  // needs Spring Framework 7, so that module is built against Boot 4.
  val springBoot4AutoConfigure = "org.springframework.boot" % "spring-boot-autoconfigure" % Versions.springBoot4
  // What a Spring Boot 4 application with spring-boot-starter-actuator has, for springBootStarterBoot4's specs.
  val springBoot4: Seq[ModuleID] = Seq(
    "spring-boot-autoconfigure",
    "spring-boot-actuator",
    "spring-boot-actuator-autoconfigure",
    "spring-boot-health",
    "spring-boot-micrometer-metrics",
    "spring-boot-starter-test",
    "spring-boot-test-autoconfigure",
    "spring-boot-testcontainers"
  ).map(name => "org.springframework.boot" % name % Versions.springBoot4)
  // Spring AI's model API (ChatModel, EmbeddingModel, messages, tool callbacks), for llm4s-spring-ai (#2278), and its
  // ChatClient, which the module's specs and the sample build over the adapted model.
  val springAiModel      = "org.springframework.ai" % "spring-ai-model"       % Versions.springAi
  val springAiClientChat = "org.springframework.ai" % "spring-ai-client-chat" % Versions.springAi
  // Test-only in llm4s-spring-ai: a real OpenAiChatModel, against a local server, for SpringAiLlmClient (#2645).
  val springAiOpenAi = "org.springframework.ai" % "spring-ai-openai" % Versions.springAi
  // Note: neo4j-harness is not included as a dependency because neo4j-harness 5.26.x
  // has a hard-coded incompatibility with Netty 4.1.115.Final on modern JVMs.
  // Integration tests use a real Neo4j instance via Neo4jGraphStore.local().
}

object Common {
  val scala3 = "3.7.1"

  /**
   * The minimum JDK of every llm4s artifact, and the bytecode level the build emits for it (#1493).
   *
   * llm4s needs JDK 21: `llm4s-core` starts virtual threads (`ToolRegistry`, `Thread.ofVirtual`) and `llm4s-agent`
   * depends on Ox, whose own classes are JDK 21 bytecode (class-file version 65). Without a pinned level the Scala
   * compiler emitted version 52 (Java 8) and `javac` the version of whichever JDK ran the build, so the bytecode said
   * nothing about the floor, and a release built on a newer JDK would have shipped Java classes that JDK 21 cannot
   * load. Pinning it makes a JDK older than 21 fail at once with `UnsupportedClassVersionError`, and keeps the build
   * from using an API newer than 21 when it runs on a newer JDK. scripts/check-doc-support.sh fails when a project
   * or a Gradle build targets anything else, or a doc names another floor; `JavaReleaseSpec` (core, java-api) reads
   * the compiled classes' version.
   */
  val javaRelease = "21"

  private val scala3CompilerOptions = Seq(
    "-java-output-version",
    javaRelease,
    "-explain",
    "-explain-types",
    "-Wunused:nowarn",
    "-feature",
    "-unchecked",
    "-source:3.3",
    "-Wsafe-init",
    "-deprecation",
    "-Wunused:all",
    "-Werror"
  )

  def scalacOptionsForVersion(scalaVersion: String): Seq[String] =
    scala3CompilerOptions
}

/**
 * Per-module coverage policy.
 *
 * Every project in the build must make an explicit decision: either a statement-coverage
 * floor (`coverageFloor(n)`) or an explicit opt-out (`coverageDisabled`). There is
 * deliberately no inherited default - `ThisBuild / coveragePolicy` is `Undeclared`, and
 * the root `coveragePolicyCheck` task fails the build for any project still sitting on it.
 * That way a newly carved module cannot silently inherit somebody else's threshold.
 *
 * Floors are set from a measured baseline rounded DOWN to the nearest 5, so a module has
 * headroom for normal churn. Floors ratchet upward over time; they are never lowered.
 */
object Coverage {
  import scoverage.ScoverageKeys

  sealed trait Policy
  object Policy {

    /** No decision has been made for this project - `coveragePolicyCheck` treats this as an error. */
    case object Undeclared extends Policy

    /** Statement coverage must stay at or above `pct` percent. */
    final case class Floor(pct: Int) extends Policy

    /** Coverage is deliberately not measured for this project. */
    case object Disabled extends Policy
  }

  val coveragePolicy: SettingKey[Policy] =
    settingKey[Policy]("Explicit per-module coverage policy (floor or deliberate opt-out)")

  /**
   * Require at least `pct`% statement coverage for this module, failing the build below it.
   * A floor of 0 is a legitimate (measured) declaration for a module whose tests live
   * elsewhere - it keeps coverage measured and reported, and is ratcheted up once the
   * module grows its own tests.
   */
  def coverageFloor(pct: Int): Seq[Def.Setting[?]] = {
    require(pct >= 0 && pct <= 100, s"coverage floor must be in 0..100, got $pct")
    Seq(
      coveragePolicy                         := Policy.Floor(pct),
      ScoverageKeys.coverageMinimumStmtTotal := pct.toDouble,
      ScoverageKeys.coverageFailOnMinimum    := true
    )
  }

  /** Deliberately exclude this module from coverage measurement. */
  val coverageDisabled: Seq[Def.Setting[?]] = Seq(
    coveragePolicy                      := Policy.Disabled,
    ScoverageKeys.coverageEnabled       := false,
    ScoverageKeys.coverageFailOnMinimum := false
  )

  /** Human-readable rendering used by the `coveragePolicyCheck` report. */
  def describe(policy: Policy): String = policy match {
    case Policy.Floor(pct) => s"floor ${pct}%"
    case Policy.Disabled   => "disabled"
    case Policy.Undeclared => "UNDECLARED"
  }
}
