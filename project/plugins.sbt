addSbtPlugin("com.github.sbt" % "sbt-native-packager" % "1.13.0")
addSbtPlugin("org.scalameta"  % "sbt-scalafmt"        % "2.6.2")
// Maven deployment
addSbtPlugin("com.github.sbt" % "sbt-pgp"        % "2.4.0")
addSbtPlugin("com.github.sbt" % "sbt-ci-release" % "1.12.1")
addSbtPlugin("com.github.sbt" % "sbt-dynver"     % "5.2.0")
// Cross-compilation support
addSbtPlugin("com.typesafe" % "sbt-mima-plugin" % "1.2.1")

// Test coverage
addSbtPlugin("org.scoverage" % "sbt-scoverage" % "2.4.4")

// Scalafix for linting and rewrites
addSbtPlugin("ch.epfl.scala" % "sbt-scalafix" % "0.14.10")

// JMH performance benchmarks
addSbtPlugin("pl.project13.scala" % "sbt-jmh" % "0.4.8")

// CycloneDX software bill of materials: `sbt publishedSboms`, attached to each GitHub release (docs/reference/sbom.md)
addSbtPlugin("com.github.sbt" % "sbt-sbom" % "0.7.0")

// Tests of the build's own policy code (project/src/test/scala): `sbt "reload plugins" test`, run by CI's quick checks
libraryDependencies += "org.scalatest" %% "scalatest" % "3.2.20" % Test

// The build definition compiles without warnings, and stays that way (#3191): sbt 2 compiles it as Scala 3.
scalacOptions ++= Seq("-deprecation", "-Werror")
