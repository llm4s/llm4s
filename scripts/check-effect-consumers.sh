#!/usr/bin/env bash
# Verify the published effect and Tapir artifacts as separate downstream projects (#4606).
# First publish the build to Maven local, as the consumer CI job does.
# Usage: scripts/check-effect-consumers.sh <published-version>
set -euo pipefail

VERSION="${1:?usage: check-effect-consumers.sh <published-version>}"
[[ "$VERSION" =~ ^[0-9A-Za-z.+-]+$ ]] || { echo "Invalid version"; exit 1; }
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/project" "$WORK/legacy/src/main/scala" "$WORK/consumer/src/main/scala" "$WORK/tapirOnly/src/main/scala"
cp "$ROOT/project/build.properties" "$WORK/project/build.properties"

# A separately compiled library really uses the old runtime. The application both declares the old
# versions and brings llm4s-effect, proving ordinary resolution selects the new runtime.
cat >"$WORK/build.sbt" <<SBT
ThisBuild / scalaVersion := "3.7.1"
ThisBuild / resolvers += Resolver.mavenLocal
lazy val checkRuntime = taskKey[Unit]("Check the downstream resolved runtime artifacts")
def checkJars(expected: Set[String], forbidden: Set[String], jars: Set[String]): Unit = {
  require(expected.subsetOf(jars), s"Missing runtime artifacts: \${expected -- jars}")
  require(forbidden.intersect(jars).isEmpty, s"Unexpected runtime artifacts: \${forbidden.intersect(jars)}")
}
def runtimeSettings(ce: String, fs: String) = Seq(
  libraryDependencies ++= Seq("org.typelevel" %% "cats-effect" % ce, "co.fs2" %% "fs2-core" % fs)
)
lazy val legacy = project.settings(runtimeSettings("3.5.7", "3.11.0")).settings(
  checkRuntime := {
    val conv = fileConverter.value
    val jars = (Runtime / dependencyClasspath).value.map(a => conv.toPath(a.data).getFileName.toString).toSet
    checkJars(Set("cats-effect_3-3.5.7.jar", "fs2-core_3-3.11.0.jar"), Set.empty, jars)
  }
)
lazy val consumer = project.dependsOn(legacy).settings(runtimeSettings("3.5.7", "3.11.0")).settings(
  libraryDependencies += "org.llm4s" %% "llm4s-effect" % "$VERSION",
  checkRuntime := {
    val conv = fileConverter.value
    val jars = (Runtime / dependencyClasspath).value.map(a => conv.toPath(a.data).getFileName.toString).toSet
    checkJars(Set("cats-effect_3-3.7.1.jar", "cats-effect-kernel_3-3.7.1.jar",
      "cats-effect-std_3-3.7.1.jar", "fs2-core_3-3.13.0.jar"),
      Set("cats-effect_3-3.5.7.jar", "fs2-core_3-3.11.0.jar"), jars)
  }
)
lazy val tapirOnly = project.settings(
  libraryDependencies += "org.llm4s" %% "llm4s-tapir" % "$VERSION",
  checkRuntime := {
    val conv = fileConverter.value
    val jars = (Runtime / dependencyClasspath).value.map(a => conv.toPath(a.data).getFileName.toString)
    require(!jars.exists(n => n.startsWith("cats-effect") || n.startsWith("fs2-")), "Tapir-only consumer acquired an effect runtime")
  }
)
SBT
cat >"$WORK/legacy/src/main/scala/Legacy.scala" <<'SCALA'
import cats.effect.{IO, Resource}
import fs2.Stream

object Legacy {
  def result: IO[String] =
    Resource.make(IO.pure("old"))(_ => IO.unit).use { value =>
      Stream.emits(List(value, "runtime")).covary[IO].compile.toList.map(_.mkString(" "))
    }
}
SCALA
cat >"$WORK/consumer/src/main/scala/Consumer.scala" <<'SCALA'
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.llm4s.effect.cats.LLMClientIO
import org.llm4s.llmconnect.LLMClient
import org.llm4s.llmconnect.model.*
import org.llm4s.types.Result
import org.llm4s.types.ProviderModelTypes.ModelName
import java.time.Instant

object Consumer {
  def main(args: Array[String]): Unit = {
    val completion = Completion("id", Instant.EPOCH, ModelName("fixture"), AssistantMessage(Some("hello")))
    val client = new LLMClient {
      def complete(c: Conversation, o: CompletionOptions): Result[Completion] = Right(completion)
      def streamComplete(c: Conversation, o: CompletionOptions)(onChunk: StreamedChunk => Unit): Result[Completion] = {
        onChunk(StreamedChunk("id", Some("hello")))
        Right(completion)
      }
      def contextWindow: Int = 4096
      def reserveCompletion: Int = 256
    }
    val wrapped = LLMClientIO[IO](client)
    val conversation = Conversation(Seq(UserMessage("ping")))
    val checked = for {
      legacy <- Legacy.result
      answer <- wrapped.complete(conversation)
      chunks <- wrapped.streamComplete(conversation).compile.toList
    } yield {
      require(legacy == "old runtime")
      require(answer.content == "hello")
      require(chunks.flatMap(_.contentDelta) == List("hello"))
    }
    checked.unsafeRunSync()
  }
}
SCALA
cat >"$WORK/tapirOnly/src/main/scala/TapirOnly.scala" <<'SCALA'
import org.llm4s.tapir.EndpointTools
import sttp.tapir.*

object TapirOnly {
  def main(args: Array[String]): Unit = {
    val tool = EndpointTools.tool("ping", endpoint.get.in("ping").out(stringBody))
    require(EndpointTools.requiringApproval(tool).isEmpty)
  }
}
SCALA
(cd "$WORK" && sbt 'legacy/checkRuntime; consumer/checkRuntime; consumer/run; tapirOnly/checkRuntime; tapirOnly/run')
