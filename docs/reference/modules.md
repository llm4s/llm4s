---
layout: page
title: Modules
description: "Every published LLM4S artifact: its stability tier, what it is for, the llm4s modules it depends on, and its guide."
search_title: "LLM4S modules: every artifact, its tier and how to add it"
parent: Reference
nav_order: 3
type: reference
---

# Modules
{: .no_toc }

LLM4S is `llm4s-core` and the modules around it, all released together at one version (the latest is
{{ site.data.project.latest_release }}). Add `llm4s-core`, the module of each provider you call, and the modules for
the features you use.
{: .fs-5 .fw-300 }

The table is generated from the build on `main`, not written by hand: `sbt generateModulesCatalogue` writes
`docs/_data/modules.yml` from each published project, its POM description, its `dependsOn` and its tier, and Quick
Checks fails when the committed file differs from the build. So it can list a module that no release has published
yet: such a row says **Not yet released**, and its dependency will not resolve at
{{ site.data.project.latest_release }}; it ships in the next release. Every other row is on Maven Central at
{{ site.data.project.latest_release }}.

1. TOC
{:toc}

## Coordinates

Every artifact is in the group `org.llm4s` on Maven Central. sbt, Scala CLI and Mill add the Scala 3 suffix
themselves; Maven and Gradle write it (`_3`):

```sbt
val llm4sVersion = "{{ site.data.project.latest_release }}"

libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-core" % llm4sVersion,
  "org.llm4s" %% "llm4s-rag"  % llm4sVersion,          // any module from the table
  "org.llm4s" %% "llm4s-testkit" % llm4sVersion % Test // a "test" module
)
```

```xml
<dependency>
  <groupId>org.llm4s</groupId>
  <artifactId>llm4s-rag_3</artifactId>
  <version>{{ site.data.project.latest_release }}</version>
</dependency>
```

Three artifacts differ:

- `llm4s-kotlin-api` is built by Gradle and has **no** `_3` suffix in any build tool:
  `implementation("org.llm4s:llm4s-kotlin-api:{{ site.data.project.latest_release }}")`.
- `llm4s-scalafix` is a Scala 2.13 build-tool artifact that Scalafix loads, never an application dependency:
  `ThisBuild / scalafixDependencies += "org.llm4s" %% "llm4s-scalafix" % llm4sVersion` ([Scalafix](scalafix)).
- `llm4s-bom` is a POM with no code and no suffix, below.

## The BOM

`org.llm4s:llm4s-bom` pins every artifact in the table except `llm4s-scalafix` to one version, so a Maven or
Gradle build states the version once and leaves it off every module. sbt has no BOM import: keep one `val` for the
version, as above.

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>org.llm4s</groupId>
      <artifactId>llm4s-bom</artifactId>
      <version>{{ site.data.project.latest_release }}</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
```

In Gradle, `implementation(platform("org.llm4s:llm4s-bom:{{ site.data.project.latest_release }}"))`;
[Installation](../getting-started/installation#align-versions-with-the-bom) covers Gradle's `enforcedPlatform` and
Mill.

## Tiers

The tier says what an upgrade may change ([1.0 Scope](v1-scope), [compatibility policy](compatibility-policy)):

- **Frozen**: source and binary compatible across 1.x; MiMa checks it against 1.0.0. A Frozen module may also hold
  Beta or Experimental packages, listed after its tier; the [1.0 Scope](v1-scope#package-map) names them.
- **Beta**: implemented and usable; the API may still change in a minor release, with a migration note.
- **Experimental**: may change in any minor release.

**Depends on** lists the llm4s modules an artifact brings with it; *optional* ones are `provided` or `optional`
dependencies, which you add yourself when you use the part that needs them. Third-party libraries are not listed
here: each artifact's POM on [Maven Central](https://central.sonatype.com/namespace/org.llm4s) names them. A **test**
module belongs in your test scope (`% Test`).

## Core

{% include modules-table.md area="Core" %}

## Providers

{% include modules-table.md area="Providers" %}

## Credentials and HTTP transport

{% include modules-table.md area="Credentials and HTTP transport" %}

## Agents and tools

{% include modules-table.md area="Agents and tools" %}

## RAG, memory and knowledge graphs

{% include modules-table.md area="RAG, memory and knowledge graphs" %}

## Typed APIs

{% include modules-table.md area="Typed APIs" %}

## Images and speech

{% include modules-table.md area="Images and speech" %}

## Observability

{% include modules-table.md area="Observability" %}

## Effect systems and streaming

{% include modules-table.md area="Effect systems and streaming" %}

## Java, Kotlin and Spring

{% include modules-table.md area="Java, Kotlin and Spring" %}

## Testing

{% include modules-table.md area="Testing" %}

## Tooling and build

{% include modules-table.md area="Tooling and build" %}
