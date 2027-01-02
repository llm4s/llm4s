import sbtcrossproject.CrossPlugin.autoImport.{ crossProject, CrossType }

ThisBuild / scalaVersion := "3.7.1"

val llm4s  = "1.1.0"
val http4s = "0.23.30"

lazy val shared = crossProject(JVMPlatform, JSPlatform)
  .crossType(CrossType.Pure)
  .in(file("shared"))
  .settings(libraryDependencies += "com.lihaoyi" %%% "upickle" % "4.4.3")

lazy val server = (project in file("server"))
  .dependsOn(shared.jvm)
  .settings(
    run / fork          := true,
    run / baseDirectory := (ThisBuild / baseDirectory).value,
    libraryDependencies ++= Seq(
      "org.llm4s"     %% "llm4s-core"          % llm4s,
      "org.llm4s"     %% "llm4s-agent"         % llm4s,
      "org.llm4s"     %% "llm4s-effect"        % llm4s,
      "org.llm4s"     %% "llm4s-ollama"        % llm4s,
      "org.llm4s"     %% "llm4s-testkit"       % llm4s,
      "org.http4s"    %% "http4s-ember-server" % http4s,
      "org.http4s"    %% "http4s-dsl"          % http4s,
      "org.http4s"    %% "http4s-ember-client" % http4s  % Test,
      "org.scalatest" %% "scalatest"           % "3.2.20" % Test
    )
  )

lazy val ui = (project in file("ui"))
  .enablePlugins(ScalaJSPlugin)
  .dependsOn(shared.js)
  .settings(
    name                            := "chat-ui",
    scalaJSUseMainModuleInitializer := true,
    libraryDependencies += "com.raquo" %%% "laminar" % "17.2.1"
  )
