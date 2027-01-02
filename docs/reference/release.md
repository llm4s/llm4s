---
layout: page
title: Release Process
description: "How an LLM4S release is made: tag format, release steps, the docs deploy, what is published and how to verify a release."
parent: Contribute
nav_order: 6
permalink: /contribute/release
redirect_from:
  - /reference/release
  - /reference/release.html
cites_open_issues: [2330, 3112]
type: project
---

# Release Process

## Creating a New Release

### 1. Tag Format
All release tags MUST use the `v` prefix format: `v0.3.2`, `v1.0.0`, etc. Use three numeric parts, optionally followed by a suffix such as `-RC1`
(`vMAJOR.MINOR.PATCH[-suffix]`). The release workflow runs for any `v[0-9]*` tag, but the docs deploy accepts only that form: a tag such as
`v1.0` would publish to Maven Central and then fail the `docs` job, with the artifacts already out.

### 2. Release Steps

Before tagging, update the [support table](../reference/support-policy#current-lines) (see
[Update the support table](#update-the-support-table)).

```bash
# 1. Ensure you're on main branch with latest changes
git checkout main
git pull origin main

# 2. Create and push the version tag (ALWAYS use 'v' prefix)
git tag v0.3.2
git push origin v0.3.2

# 3. The GitHub Actions release workflow does the rest -- see below.
```

### Update the support table

`docs/_data/support.yml` has one entry per release line, newest first, rendered on the
[Support Policy](../reference/support-policy); its header lists the fields. Change it in the same pull request that
prepares the release:

| Release | Change |
|---|---|
| A patch (X.Y.Z) | The line's `version` and `released`. Nothing else. |
| A minor before 1.0 (0.7.0; none is left) | Add the new line first: `line`, `version`, `released`, `status: "latest"`. The line it replaces becomes `superseded`, with `ended_on` the release date. |
| 1.0.0 | Add the `1.0` line as `latest`. `0.7` becomes `security-only`, with `security_until` three months after the release date. Every older 0.x line becomes `eol`, keeping its `ended_on`. |
| A minor from 1.1 | Add the new line as `latest`. The previous 1.x minor becomes `security-only`, with `security_until` three months after the release date. |
| Any release | A `security-only` line whose `security_until` has passed becomes `eol`, with `ended_on` that date. |

The end dates follow [Supported lines](../reference/support-policy#supported-lines); state each new `security_until` in
the release notes ([End of support](../reference/support-policy#end-of-support)).

`scripts/check-support-table.sh` checks the table: the fields each status needs (`security_until` for `security-only`,
`ended_on` for `superseded` and `eol`), one `latest` line and it first, and that it is the newest CHANGELOG release; a
`security-only` line whose date has passed is a warning. Quick Checks fails when the table lacks
the newest CHANGELOG release, and the release workflow's `support-table` job fails a tag that is not the table's
`latest` line, before `publish` runs. A pre-release tag (`v1.0.0-RC1`) is not a support line and is not checked.

### Write the News post

Every minor release, and every patch worth announcing, gets a post on [llm4s.org/news](/news/), which also feeds
`feed.xml` (Atom) and the home page's "Latest" strip. In the same pull request that prepares the release, after the
CHANGELOG section `## [<version>] - <date>` is final:

```bash
scripts/new-release-post.sh 0.6.0   # drafts docs/_posts/<date>-llm4s-0.6.0.md from the CHANGELOG section
```

The draft carries the front matter (`title`, `description`, the share `image`, `tags: [release]`, `version`), the
section's highlights or entries, its breaking changes, the dependency line and the links to the CHANGELOG section and
the GitHub release. Rewrite the summary into a sentence or two on what is new and why it matters, cut the lists to what
a user acts on, link upgrade notes to `docs/migrations/` or the migration guide, and set `date:` to the release's time
if you want two posts of one day in order. That time must already be past when the docs deploy runs: Jekyll leaves
out a post dated in the future, which is how the 0.7.0 post, dated noon on its release day, was missing from the site
that morning. A post carries no Scala code: link to the compile-checked guide pages
instead. `scripts/check-docs-site-links.sh` checks its links.

The release workflow's `docs` job warns (`scripts/new-release-post.sh --check`) when the tag has no post; it does not
fail the release. A post merged to `main` after the tag is deployed with the next docs deploy.

Other posts use the same feed with their own tag: `community` (Dev Hour recaps, GSoC results, talks with their
recordings) or `guides` (a summary of an external article, or a cross-post with `canonical_url` set to the
original). Each tag gets its own feed at `/feed/by_tag/<tag>.xml` once a post uses it.

### Pre-tag checklist

Everything below goes in the pull request that prepares the release, and is merged before the tag is pushed. Each
release costs part of the organisation's monthly Sonatype quota ([What is published](#what-is-published-to-maven-central)),
so there are few of them: 0.6.0, then 0.7.0, which set the compatibility baseline, then 1.0.0, with no release in
between ([After the baseline](../reference/api-stability#after-the-baseline)). Roughly one release a month fits; a
security patch takes that slot ahead of a planned release, and minor releases come at most about once a
quarter ([Support Policy](../reference/support-policy#release-cadence)).

**Every release:**

- [ ] Fold the changelog fragments into `[Unreleased]`: `scripts/changelog-fragments.sh assemble` appends each
      `changelog.d/<area>/<issue>.md` to its area's list, in issue order, and deletes it; commit the result.
- [ ] Rename `## [Unreleased]` in `CHANGELOG.md` to `## [X.Y.Z] - <date>`, add its `### Highlights`, and open a new,
      empty `[Unreleased]`. Every entry under `### Breaking changes` links its note in the
      [Migration Guide](../reference/migration).
- [ ] Add the version's entry point to the [0.x to 1.0 upgrade index](../migrations/0x-to-1x) and a row to the
      [Migrations](../migrations/) table.
- [ ] [Update the support table](#update-the-support-table) and [write the News post](#write-the-news-post).
- [ ] Set the RFCs implemented in this release to their version: the index in [RFCs](../rfcs/) and each RFC's
      **Status** line (an RFC implemented since the previous release says "release after X.Y.Z" until then).
- [ ] Update "Current documented version series" under [Version Numbering](#version-numbering) and the Quick Status
      table of the [Roadmap](../reference/roadmap).
- [ ] Check that everything the release is for is on the commit you will tag
      ([What gets published](#3-what-gets-published-is-whatever-the-tagged-commit-aggregates)).
- [ ] Re-run the verified routes of the [Spark](../guide/spark) and [Flink](../guide/flink) guides against the
      release's artifacts (a release candidate, or the staged artifacts), and set each guide's "**Verified:** date,
      with llm4s X.Y.Z" line and its dependency tables to the release.
- [ ] Check the model ids the guides and samples use against each vendor's model and deprecation pages (Anthropic,
      OpenAI, Gemini, Bedrock), replace any that is retired or retires within three months, and give each id an entry
      in the bundled model metadata ([Model Metadata](../reference/model-metadata#embedded-overrides)): refresh the
      LiteLLM snapshot, or add an override.
- [ ] [Refresh the bundled model metadata](../reference/model-metadata#refreshing-the-snapshot) from LiteLLM
      upstream, review the ids it removes, and delete the overrides upstream now carries.
- [ ] Set the version pins nothing derives from the build: in `README.md` the "current release" line, the sbt snippet
      and `--llm4s_version`; `-Pllm4sVersion` in `docs/guide/helidon.md` and `docs/guide/micronaut.md`; the
      `maintained` row of `docs/reference/best-practices.md`; the "road to 1.0" timeline in `docs/index.md`; and the
      usage examples in `scripts/verify-release.sh`. The `modules/gradle-demo` pins (`build.gradle`,
      `build.gradle.kts`, `GradleSnippets.scala`) resolve the release from Maven Central, so they move in a follow-up
      pull request once it is there.
- [ ] Check that the [llm4s.g8](https://github.com/llm4s/llm4s.g8) template compiles against the release (a release
      candidate, or the staged artifacts): `sbt new llm4s/llm4s.g8 --llm4s_version=X.Y.Z`, then `sbt compile` in the
      project it generates. Fix the template before the tag if it does not.
- [ ] Check that every mechanical rename since the previous release has a Scalafix rule
      ([Scalafix](../reference/scalafix#migration-rules)) or is listed in the Migration Guide's
      [changes no rule automates](https://github.com/llm4s/llm4s/blob/v1.1.0/docs/reference/migration.md#changes-since-051-that-no-rule-automates).
- [ ] Confirm that the month's Sonatype window has room for the release before tagging: `sbt listPublishedArtifacts`
      lists what a release uploads, and the bundle is checked against `CentralBundle.MaxFiles`
      ([What is published to Maven Central](#what-is-published-to-maven-central)).

**0.7.0, the baseline release, in addition:**

- [ ] Review `llm4s-agent`'s tiers one last time (`sbt stabilityTierCheck` covers it since
      [#2778](https://github.com/llm4s/llm4s/issues/2778)): the `@Stable` core of
      [#2785](https://github.com/llm4s/llm4s/issues/2785) is what 1.0 promises, everything else `@Experimental`.
      Check that no Stable overload shares its name with an `@Experimental` one, which MiMa would skip with it
      ([What MiMa Covers](../reference/api-stability#what-mima-covers)). A Beta part added to a frozen module since is
      listed in `stabilityExperimentalFiles`, so it stays out of the baseline
      ([The Baseline](../reference/api-stability#the-baseline)).
- [ ] Run `scripts/mima-dry-run.sh` on the commit to tag ([Release readiness](#release-readiness-a-mima-dry-run)).
- [ ] Add the umbrella Scalafix rule `Llm4sMigrateFrom_0_7`, for code compiled against 0.7.x, the way
      `Llm4sMigrateFrom_0_6` is built: each rule for a break after 0.7.0 joins it and every older umbrella
      ([Scalafix](../reference/scalafix#migration-rules)).
- [ ] After the release is on Central, set `mimaBaselineVersion = Some("0.7.0")` in a follow-up pull request
      ([Setting and bumping the baseline](../reference/api-stability#setting-and-bumping-the-baseline); done), and change the pages that
      said no baseline was set yet ([API Stability](../reference/api-stability), [Compatibility and Deprecation Policy](../reference/compatibility-policy),
      [1.0 Scope](../reference/v1-scope), [Enterprise Evaluation](../reference/enterprise-evaluation), `SECURITY.md`, this page).

**1.0, in addition:**

- [x] In the support table, mark 0.7.x `security-only` with `security_until` three months after 1.0 (critical fixes),
      and every older 0.x line `eol` ([Update the support table](#update-the-support-table)) (done: 2027-02-25).
- [x] Publish the Scalafix migration rules as `org.llm4s::llm4s-scalafix` with the release
      ([#2330](https://github.com/llm4s/llm4s/issues/2330); [Scalafix](../reference/scalafix#migration-rules)): the
      `scalafixRules` project is in the root aggregate, so `sbt ci-release` publishes `llm4s-scalafix_2.13`, and the
      one-line command is in the [1.0 upgrade notes](../migrations/0x-to-1x#upgrading-to-100) (done).
- [x] Set `CentralBundle.MaxFiles` (`project/CentralBundle.scala`), and the limit this page states, to the monthly file
      limit Sonatype allows the organisation: 1,100. With `llm4s-scalafix` a release uploads 1,004 files (984 in the
      sbt bundle, 20 from `llm4s-kotlin-api`)
      ([What is published to Maven Central](#what-is-published-to-maven-central)).
- [x] Once 1.0.0 is on Maven Central, run the documented command against it
      ([Running a migration rule](../reference/scalafix#running-a-migration-rule)) (done: on a project compiled
      against 0.7.0, `Llm4sMigrateFrom_0_7` from `llm4s-scalafix` 1.0.0 rewrote the errors' providers, and the result
      compiled against 1.0.0).
- [ ] Propose `llm4s-scalafix` for Scala Steward's `scalafix-migrations`, a pull request to
      `scala-steward-org/scala-steward` ([#2330](https://github.com/llm4s/llm4s/issues/2330)). Scala Steward picks a
      migration by the version an update crosses, not by the version it starts from, so one entry can name one
      umbrella rule: `Llm4sMigrateFrom_0_7` for an update to 1.0.0.
- [x] Once 1.0.0 is on Maven Central, in one follow-up pull request: set `mimaBaselineVersion = Some("1.0.0")`
      ([Setting and bumping the baseline](../reference/api-stability#setting-and-bumping-the-baseline)) and change the
      pages that say the baseline is still 0.7.0, and move the pins that resolve the release from Central:
      `docs/_data/project.yml`, `modules/gradle-demo`, the notebooks, and the Mill, Scala CLI, Flink, Spark, JBang,
      Maven, Helidon and Micronaut samples. The Flink sample builds an error with a `String` provider, which 1.0.0
      does not compile ([migration note](../reference/migration#an-errors-provider-is-a-providerid-2936)), so it
      changes with its pin: `ServiceError(500, ProviderId("scripted"), ...)` in
      `modules/samples/flink/EnrichTickets.scala` (done; `Llm4sMigrateFrom_1_0`, with `scalafixInput10` and
      `scalafixTests10`, was added with it).
- [x] Move the [llm4s.g8](https://github.com/llm4s/llm4s.g8) template to 1.0.0: its default `llm4s_version`, and
      `RateLimitError(ProviderId("openai"))` in its `PromptExecutorSpec`, which 1.0.0 does not compile with a `String` (done).
- [x] Build the site as `pages.yml` does (`bundle exec jekyll build` in `docs/`, Ruby 3.2) and check `_site`: no
      `design/`, `superpowers/`, `events_details/`, `community/launch-1.0` or `people/README` output; the root
      `README.md` excluded but every other `README`-named page still built; `/PRODUCTION_DEPLOYMENT` redirecting to
      the [Production Deployment](../guide/production-deployment) guide; and "Real-World Application Patterns" in the
      sidebar under User Guide (done for 1.0.0, in a Ruby 3.2 container; both release posts of the day built).
- [x] Run `WatsonXAssumptionProbeSpec` (`modules/it`, `@Cloud`) against a real watsonx.ai account and record which
      assumptions held on the [IBM watsonx.ai](../guide/providers#ibm-watsonxai) section; without an account, keep
      every page's statement that `llm4s-watsonx` ships unverified against the live service (no account at 1.0.0: the
      probe was not run and the statements stay).
- [x] Release-day wording pass (done for 1.0.0; the quotations below are what each page said before it): the pages that call LLM4S pre-1.0 or say the compatibility promise is still to come.
      In `README.md`, "Current Status" ("LLM4S is under active pre-1.0 development", "The path to 1.0 is focused on");
      `docs/why-llm4s.md` ("LLM4S is pre-1.0 and Scala 3 only", "Frozen modules will be binary compatible across 1.x");
      `docs/index.md` ("Latest release, on the road to 1.0", and "The road to 1.0" timeline with its "0.7.0" step);
      `docs/scala-ai/llm-framework.md` ("it is pre-1.0: the API can still change between releases");
      `docs/guide/comparison.md` ("A stable 1.0 API", "You need a stable, frozen API today. LLM4S is pre-1.0");
      `docs/guide/migrating-from-scala-llm-clients.md` ("You need a stable API today. LLM4S is pre-1.0");
      `docs/guide/writing-a-provider.md` ("reaches a binary-compatibility baseline (MiMa) at a pre-1.0 release");
      `docs/guide/agents/multiple-machines.md` ("planned with the 1.0 compatibility"); and on the reference pages
      above, the "Before the baseline" rows and the [Roadmap](../reference/roadmap).

### What the tag starts

Pushing the tag is the whole procedure. Everything after it is automated, in this order:

```
ci ──────────┐
support-table┴→ publish → publish-kotlin → github-release → docs
                        │                                 └→ sbom
                        └──────────────────────────────────→ docker
```

| Job | Does |
|-----|------|
| `ci` | Full CI on the tagged commit |
| `support-table` | Fails a tag that is not the `latest` line of the [support table](#update-the-support-table), before anything is published |
| `publish` | Checks the release's Scaladoc (`sbt doc`, then `scripts/check-scaladoc-warnings.sh`: no warning in an llm4s source, none in a third-party source that `scripts/scaladoc-third-party-warnings.txt` does not list) and that every `-javadoc.jar` is the pointer jar (`sbt javadocJarCheck`), then signs and stages the sbt artifacts (`sbt ci-release`, whose bundle is [checked](#what-is-published-to-maven-central) before upload), attests the build provenance of the staged jars and POMs, and uploads them to Maven Central (`sbt sonaRelease`) |
| `publish-kotlin` | Builds, signs, checks, attests and uploads `llm4s-kotlin-api`, the Gradle-built Kotlin artifact, at the same version (see [The Kotlin artifact](#the-kotlin-artifact-llm4s-kotlin-api)) |
| `github-release` | Creates the GitHub Release for the tag |
| `docs` | Warns when the tag has no [News post](#write-the-news-post), then deploys llm4s.org with the new version in the install snippets: dispatches the docs workflow on `main`, built from the tag, and waits for it |
| `docker` | Builds and pushes the container image, and attests its provenance by digest |

### The docs deploy runs from `main`, built from the tag

The `github-pages` environment only accepts deployments from the `main` branch. A job that ran on the tag
would be rejected before it started (that is what failed v0.4.1, the first release to run it: [#1152](https://github.com/llm4s/llm4s/issues/1152)),
so the `docs` job does not deploy from the tag: it **dispatches** `pages.yml` on `main` with the tag as its `ref`
input (`scripts/dispatch-docs-deploy.sh`). The dispatched run is on `main`, so the environment accepts it, and its
build checks out the tag, so the version and the install snippets are the release's. The `docs` job waits for that run and
fails if the deploy fails; it still runs only after `github-release`, so the docs never advertise a version that is not on
Maven Central.

An environment rule for `v*` tags (Settings, Environments, `github-pages`, Deployment branches and tags) would also let a
tag-triggered deploy through, and is an equally valid alternative if a maintainer prefers it; the workflow does not need it.

To deploy the docs for a tag by hand, for example to re-run a deploy that failed, or to try the path before a release,
dispatch the workflow on `main`:

```bash
gh workflow run pages.yml --ref main -f ref=v0.5.0   # the ref must be a release tag, vX.Y.Z or vX.Y.Z-RC1
```

That redeploys the Scaladoc and the site's code from that tag, so use the **latest** release's tag unless you mean to
roll the site back. The docs themselves are versions, each built from the ref `site/versions.yml` names: after a
minor release, add its version there (`ref: vX.Y.0`, `latest: true`, and drop `latest` from the one before); after a
patch release, point the version's `ref` at the new tag. The push to `main` deploys it.

To check the path **without deploying**, add `dry_run=true`. The run does every build step (tag validation, checkout of
the tag, the aggregate Scaladoc and its package check, every version of the docs site, the Pages artifact) and skips the
deploy job, so llm4s.org is untouched. It runs in a concurrency group of its own, so it never displaces a real deploy
waiting in the `pages` group, and it works on any branch, so a change to `pages.yml` can be tried before it merges:

```bash
gh workflow run pages.yml --ref main -f ref=v0.5.0 -f dry_run=true          # the release path, build only
gh workflow run pages.yml --ref my-branch -f dry_run=true                   # a pages.yml change, build only
```

A run that is not a dry run and is not on `main` fails in its first step, before it builds, because the environment
would reject its deploy anyway.

Only a tag whose commit has the aggregate `docs` sbt project can be built by today's `pages.yml`: it runs
`sbt docs/doc`. That project arrived after v0.4.1 (in #1155), so `-f ref=v0.4.1` fails at "Generate Scaladoc"; the first
tag the release path can build is the next release. Use a dry run on `main` without `ref` to check everything except the
tag checkout until then.

### The Kotlin artifact: `llm4s-kotlin-api`

`org.llm4s:llm4s-kotlin-api` is built by Gradle (`modules/kotlin-api`), not sbt, so `sbt ci-release` does not publish it.
The `publish-kotlin` job does, after `publish`, with the same signing key and Central Portal token:

1. It checks that sbt's version (`sbt 'print ThisBuild / version'`, which sbt-dynver derives from the tag) is the tag's
   version without its `v`, and publishes the library to the runner's local Maven repository (`sbt publishM2`), so
   the Kotlin build compiles against the very `llm4s-java-api_3` the release published rather than waiting for Central.
2. `gradle publishMavenPublicationToStagingRepository -Pllm4sVersion=<version>` writes the signed publication - the
   POM, the jar, the sources jar, a javadoc jar holding the Dokka HTML of the KDoc, the Gradle module file, their
   `.asc` signatures and checksums - to `modules/kotlin-api/build/staging-deploy`. `llm4sVersion` sets both the
   artifact's version and the `llm4s-java-api_3` version it depends on; without it the build is `0.1.0-SNAPSHOT`.
3. `scripts/check-kotlin-publication.sh` (with `REQUIRE_SIGNATURES=1`) checks it: every file signed; the POM's url,
   licence, organization, scm, developers and version scheme equal to the sbt-published POMs'; a compile-scope
   dependency on `llm4s-java-api_3` at the same version and on no snapshot; and a throwaway Gradle project that imports
   `llm4s-bom` and declares `llm4s-kotlin-api` with no version compiles Kotlin code against it.
4. `scripts/publish-kotlin-api.sh` zips the version directory into a Central Portal bundle, uploads it with
   `publishingType=AUTOMATIC` (as `sbt ci-release` releases), and waits until the Portal has validated it and is
   publishing. It refuses a snapshot, an unsigned file or a missing sources or javadoc jar before uploading anything.
   It is safe to re-run: before uploading it asks Maven Central for the POM, then the Portal
   (`GET /api/v1/publisher/published` and its deployments of `llm4s-kotlin-api-<version>`), and exits 0 without
   uploading when the version is already published or publishing; a deployment an earlier run left validating is
   followed rather than uploaded again. If the Portal cannot answer those questions the script fails **without**
   uploading (fail closed): a duplicate deployment cannot be withdrawn, while a failed check only costs a re-run. The
   Portal token reaches `curl` in a `0600` header file, never on its command line.

`github-release` waits for `publish-kotlin`, not only for `publish`. That is deliberate: `llm4s-bom` at the release
version names `llm4s-kotlin-api`, so a Release announced before the Kotlin artifact is on its way would advertise a
BOM entry, and an install line, that do not resolve. The price is that a `publish-kotlin` failure also holds back the
GitHub Release, the docs deploy and the SBOMs; [Re-triggering a failed release](#re-triggering-a-failed-release) says
how to release them by hand.

The artifact has no `_3` suffix, since it is Kotlin, and `llm4s-bom` manages it with every other artifact, so a Gradle
build that imports the BOM declares `implementation("org.llm4s:llm4s-kotlin-api")`. `sbt listPublishedArtifacts` lists
it as a `gradle` line (`project/PublishedArtifacts.scala`, `Gradle`), so `scripts/verify-release.sh` checks it is on
Central, and `sbt publishedArtifactsCheck` requires it to be documented like any other artifact.

Every pull request runs steps 2 and 3 unsigned in the `Kotlin, Java and framework consumers` CI job, at `0.1.0-SNAPSHOT`, so a change that breaks
the publication fails there and not on release day; `scripts/test-publish-kotlin-api.sh` runs step 4 against a fake
Portal. To try it locally (it writes nothing outside the repository but the local Maven repository you name):

```bash
sbt -Dmaven.repo.local=/tmp/m2 'set ThisBuild / version := "0.1.0-SNAPSHOT"; publishM2'
(cd modules/kotlin-api && gradle -Dmaven.repo.local=/tmp/m2 publishMavenPublicationToStagingRepository)
scripts/check-kotlin-publication.sh 0.1.0-SNAPSHOT modules/kotlin-api/build/staging-deploy /tmp/m2
```

The Kotlin build needs JDK 21 to run its tests, and a Kotlin 2.0 compiler does not run on JDK 25: run Gradle on JDK 21.

### 3. What gets published is whatever the tagged commit aggregates

`sbt ci-release` publishes the root aggregate **as it exists on the tagged commit**. Work that
is on `main` but not on that commit is simply not in the release, and because Maven Central is
immutable there is no way to add it to that version afterwards -- it waits for the next one.

This has bitten us once already. The Maven relocation stubs that redirect the pre-0.4.0
coordinates ([#1146](https://github.com/llm4s/llm4s/pull/1146)) merged shortly after `v0.4.0`
was tagged, so 0.4.0 shipped without them and `org.llm4s:core % 0.4.0` still fails to resolve
rather than redirecting ([#1150](https://github.com/llm4s/llm4s/issues/1150)).

So before tagging, check that anything the release is *for* is on the commit you are about to
tag, not merely on `main`:

```bash
git merge-base --is-ancestor <commit> <tag-or-HEAD> && echo "in the release" || echo "NOT in the release"
```

A new published module needs the same check twice over: it must be on the tagged commit **and**
aggregated by the root project in `build.sbt`. A module outside the aggregate publishes nothing
and does so silently.

To see exactly what the tagged commit will publish, ask the build:

```bash
sbt -error listPublishedArtifacts   # one `artifact <id>`, `gradle <id>`, `bom <id>` or `stub <id>` per line
```

A `gradle` line is an artifact the release publishes from a Gradle build rather than from the aggregate:
`llm4s-kotlin-api`, published by the `publish-kotlin` job. It is on the tagged commit when `modules/kotlin-api` is.

`sbt publishedArtifactsCheck` (a CI quick check) fails when a published `llm4s-*` artifact has no tier in
[1.0 Scope](../reference/v1-scope) or no install line in the installation guide.

The `bom` line is `llm4s-bom`, a POM-only bill of materials that pins every real artifact to the release
version. It is generated from the same list as the `artifact` lines, and `sbt bomCheck` (a CI quick check)
fails when the generated POM disagrees with that list.

#### What is published to Maven Central

Each `artifact` is published as a POM, the jar, a sources jar and a `-javadoc.jar`. The javadoc jar is a pointer, not
the module's Scaladoc: a `README.md` and an `index.html` of under 1 KB saying the API documentation is at
[llm4s.org/scaladoc](https://llm4s.org/scaladoc/), the unified Scaladoc of every module that the docs deploy builds
from the tag (`sbt docs/doc`). Maven Central requires a javadoc jar but not its content, and each module's own Scaladoc
repeated about 6 MB of Scaladoc's fonts, scripts and images: the 0.6.0 javadoc jars were 165 MB of a 193 MB upload,
which put the release over Sonatype's monthly release-size limit for the organisation. IDEs read the sources jar for
documentation and navigation. Packaging the pointer runs no Scaladoc, so `sbt ci-release` does not run `doc`; the
`publish` job's `sbt doc` step is what checks the release's Scaladoc. `sbt javadocJarCheck` (a CI quick check, and a
`publish` step) fails when a published module has no javadoc jar, or one over 50 KB or without the pointer
(`project/JavadocPointer.scala`). `llm4s-kotlin-api`'s javadoc jar is still its Dokka HTML (about 0.5 MB).

Each of those files goes up with its `.asc` signature and its `.md5` and `.sha1` checksums, which is what Central
requires, and nothing else: 16 files a module, 4 for the BOM and each relocation stub. The limit is
**1,500 uploaded files per release**: Sonatype allows the organisation 3,000 a month (1,000 until November 2026, then
1,100 until December), so a month has room for two releases. 0.6.0 uploaded 1,752. Two things that used to go up
no longer do:

- **Checksums of the signatures** (`.asc.md5`, `.asc.sha1`). sbt checksums every file it stages, the signatures
  included, and Central says "`.asc` files don't need checksum files"
  ([requirements](https://central.sonatype.org/publish/requirements/)). The build replaces sbt's `sonaBundle`, which
  `sonaRelease` zips and uploads, with one that leaves them out (`project/CentralBundle.scala`).
  `scripts/publish-kotlin-api.sh` leaves them out of the Kotlin bundle too, with Gradle's `.sha256` and `.sha512`.
- **The CycloneDX SBOMs** (`-cyclonedx.json`), which sbt-sbom adds to every project's published artifacts. They are
  dropped from the publication (`NoSbomInPublication` in the same file) and are on the
  [GitHub Release](../reference/sbom#where-the-sboms-are) instead, where the `sbom` job attests their build provenance and attaches
  every module's.

The bundle is checked as it is built: `sonaBundle` fails on a checksum of a signature, a CycloneDX file, a file other
than a POM or jar, a file without its `.asc`, `.md5` and `.sha1`, more than 16 files for one artifact, or more than 1,500
in all. CI's `Kotlin, Java and framework consumers` job builds the same bundle on every pull request (`publishSigned sonaBundle` at a release version,
signed with a throwaway key, never uploaded). What a release uploads follows from
`sbt listPublishedArtifacts`: 16 files for each `artifact` line (the Scala 3 modules, and `llm4s-scalafix_2.13`, the
[Scalafix migration rules](../reference/scalafix#migration-rules), a Scala 2.13 build-tool artifact that the BOM does
not list), 4 for the BOM and for each relocation stub, plus 40 files
from the Gradle Kotlin build (`llm4s-kotlin-api` and `llm4s-ktor`, 20 each). The limit the bundle is checked against is `CentralBundle.MaxFiles`
(`project/CentralBundle.scala`); check a second release in a month (a patch release included) against what the first
uploaded. The bundle is the sbt artifacts only: when it fits but the release with the Gradle Kotlin build's 40 files does
not, `sonaBundle` logs a warning with the total instead of failing.
`scripts/verify-release.sh` checks the published result: each file's `.asc`, `.md5` and `.sha1`, and no `.asc.md5` or
`-cyclonedx.json`.

### 4. Do NOT create the GitHub Release by hand

The `github-release` job creates it for you, and it runs **after** `publish` succeeds. That
ordering is the point: a GitHub Release is the signal that a version is available, it is
what notifies everyone watching "Releases only", and it is what `docs` reads to decide which
version the install snippets should name.

Creating the Release manually defeats all of that. The job skips creation when a Release
already exists, so a hand-made one is accepted regardless of whether the publish went on to
succeed -- leaving a Release, a notification, and a documented coordinate for a version that
never reached Maven Central.

**Editing the generated notes afterwards is fine and encouraged.** The job only ever creates;
it never overwrites. Write whatever the release deserves once it exists.

### 5. Verify Release

- Check GitHub Actions: https://github.com/llm4s/llm4s/actions/workflows/release.yml
- Check the attestations: https://github.com/llm4s/llm4s/attestations lists the provenance of every jar, POM, SBOM
  and the image, and `scripts/verify-release.sh <version> --attestations` runs `gh attestation verify` on each
  published artifact and the image ([Verifying Releases](verifying-releases)).
- Check Docker images: https://github.com/llm4s/llm4s/pkgs/container/workspace-runner
- Verify Maven Central, with the script rather than by eye:

  ```bash
  scripts/verify-release.sh 0.5.0     # a leading v is accepted
  ```

  It asks the build which artifacts it publishes (the list above) and checks that each resolves at that
  version: the POM and the jar for a real artifact, and for `llm4s-kotlin-api` also a POM that depends on
  `llm4s-java-api_3` at that same version, a POM that carries a `<dependencyManagement>` for the
  BOM (it has no jar), and for each relocation stub (the pre-0.4.0 coordinates) a POM that carries a
  `<relocation>`. It exits non-zero and names each miss. Run against
  `0.4.0` with the stub list it reports all five stubs as missing, which is how 0.4.0 shipped
  ([#1150](https://github.com/llm4s/llm4s/issues/1150)); against `0.4.1` it passes.

  Maven Central's index can lag a successful publish, so a 404 straight after the job finishes is not
  proof of a miss: re-run before concluding one. A miss that persists cannot be fixed in that version
  ([Re-triggering a failed release](#re-triggering-a-failed-release)); it waits for the next one.

- Check the published POMs' metadata. `sbt pomMetadataCheck` (a CI quick check) already fails a build whose
  generated POMs lack a description, an https project URL, a licence, a developer or the
  `https://github.com/llm4s/llm4s` `<scm>` that Scaladex matches on. To check what actually reached Central:

  ```bash
  curl -sfO https://repo1.maven.org/maven2/org/llm4s/llm4s-core_3/0.5.0/llm4s-core_3-0.5.0.pom
  sbt "pomMetadataCheckFiles llm4s-core_3-0.5.0.pom"
  ```

  Run against 0.4.1's POM it reports three problems: the description is the artifact name, the `<scm><url>` has a
  trailing slash and the connection is the SSH form. All three were fixed after 0.4.1 (#1588).
- Check the Release's assets: the `sbom` job attaches one `<module>-<version>.bom.json` (the
  [SBOM](../reference/sbom)) and one `<module>-<version>.licences.csv` (the [licence report](../reference/licences)) per published module that
  ships a jar, all named for the tag's version:

  ```bash
  gh release view v0.5.0 --json assets --jq '.assets[].name' | grep -c '\.bom\.json$'       # one per module
  gh release view v0.5.0 --json assets --jq '.assets[].name' | grep -c '\.licences\.csv$'   # the same number
  ```

- Check Scaladex: `https://index.scala-lang.org/llm4s/llm4s` should list the new version once Scaladex has picked it up.
  See [Discoverability](#discoverability-scaladex-and-github) when it does not.
- Compile the Scala CLI quick start against the published artifacts: `gh workflow run scala-cli-quickstart.yml`.
  It checks that `modules/samples/scala-cli/hello.scala` pins the release now on Maven Central (the prepare commit
  bumps it with `docs/_data/project.yml`) and runs `scala-cli compile` on it; it also runs weekly. Locally:
  `scripts/check-scala-cli-quickstart.sh --central --compile`.
- Build and test the Mill quick start the same way: `gh workflow run mill-quickstart.yml`. It checks that
  `llm4sVersion` in `modules/samples/mill/build.mill` is the release now on Maven Central (bump it with
  `docs/_data/project.yml` in the prepare commit) and runs `./mill app.compile + app.test`; it also runs weekly.
  Locally: `scripts/check-mill-quickstart.sh --central --build`.
- Test the Flink sample: `gh workflow run flink-sample.yml`. Bump the `org.llm4s::llm4s-*` versions in
  `modules/samples/flink/project.scala` with `docs/_data/project.yml` in the prepare commit (ci.yml's
  `scripts/check-flink-guide-snippets.sh` fails otherwise); the workflow runs the sample's MiniCluster test, and also
  runs weekly. Locally: `cd modules/samples/flink && scala-cli test .`.
- Run the Almond notebooks: `gh workflow run notebooks.yml`. Bump the `org.llm4s::llm4s-*` versions in the
  `//> using dep` cells of `modules/samples/notebooks/*.ipynb` with `docs/_data/project.yml` in the prepare commit
  (ci.yml's `scripts/check-notebooks.sh` fails otherwise); the workflow executes both notebooks in the Almond kernel.

- After the docs deploy, look at the page-indexing and sitemap reports in Google Search Console and Bing Webmaster
  Tools (both sitemaps, `sitemap.xml` and `scaladoc-sitemap.xml`, should read without errors, and the new release's
  pages should not show new crawl errors). The deploy itself fails if `sitemap.xml` lists Scaladoc or PDF URLs
  (`scripts/check-site-sitemaps.sh`).

### Discoverability: Scaladex and GitHub

Scala developers look for libraries on [Scaladex](https://index.scala-lang.org). It indexes an artifact by the
POM's `<scm>` (it "associates a new artifact to a project by looking at the `scm` attribute", and supports only
public GitHub repositories), and it ranks search results by the GitHub repository's name (boost 6), organization (5),
**description (4)** and **topics (4)**, then the artifact names (2) and the README (0.5)
([how it works](https://github.com/scalacenter/scaladex#how-it-works),
[improving visibility](https://github.com/scalacenter/scaladex/blob/main/doc/user/improve-visibility.md)). The POM
side is in the build and guarded by `pomMetadataCheck`. The rest are repository settings or requests upstream, so they
need a maintainer:

- **GitHub topics** (Settings, General, the About gear, or
  `gh repo edit llm4s/llm4s --add-topic scala,scala3,llm,llm-agents,ai-agents,rag,mcp,openai,anthropic,ollama,genai,tool-calling`).
  These are the words a Scala developer types when looking for this; there are none today.
- **Repository description:** today "Agentic  and LLM Programming in Scala" (with a double space). One sentence that
  names what it is helps both Scaladex and GitHub search, for example "Scala 3 toolkit for LLM applications: one client
  for OpenAI, Anthropic, Gemini, Ollama and more, agents, tool calling, RAG and MCP".
- **Repository homepage:** empty today; set it to `https://llm4s.org`. Scaladex shows it as the project's website.
- **If the project is still missing after a release:** several projects published through the Sonatype Central Portal
  were reported missing in mid-2026, and in each case a Scaladex maintainer added the project by hand on
  request ([scaladex#1715](https://github.com/scalacenter/scaladex/issues/1715),
  [#1716](https://github.com/scalacenter/scaladex/issues/1716),
  [#1717](https://github.com/scalacenter/scaladex/issues/1717); an automatic fallback is proposed in
  [scaladex#1718](https://github.com/scalacenter/scaladex/pull/1718)). Open an issue there titled "llm4s (org.llm4s) is
  not indexed", giving the repository, the group id `org.llm4s`, an artifact such as
  `https://repo1.maven.org/maven2/org/llm4s/llm4s-core_3/` and the POM's `<scm>`. A `claims.json` entry in
  scaladex-contrib is only for artifacts whose POM has no usable `<scm>`, which ours has. Scaladex reads no
  repository file such as `.scaladex.json`, so there is nothing to add here.
- **Once the listing exists:** add the Scaladex badge beside the Maven Central one in `README.md`
  (`[![llm4s-core Scala version support](https://index.scala-lang.org/llm4s/llm4s/llm4s-core/latest-by-scala-version.svg)](https://index.scala-lang.org/llm4s/llm4s/llm4s-core)`)
  and a Scaladex link in the installation guide. Until then that badge renders "project not found", so it is not added.

## Merging after 1.0

A minor release is tagged on `main`, so `main` is always the next 1.x minor: everything merged there ships in it.
Before merging, decide what kind of change the pull request is and label it.

| The pull request | Label | Merged to | Ships in |
|---|---|---|---|
| Fixes a bug, or changes docs, tests, the build or `private[llm4s]` code | `semver:patch` | `main`, then cherry-picked to the current `release/1.N.x` branch if it should go out before the next minor | a patch, or the next minor |
| Adds an API, an overload, a config key, or deprecates something | `semver:minor` | `main` | the next minor |
| Changes an `@Experimental` type, or a Beta or Experimental module | `semver:minor` | `main`, with a line under the CHANGELOG's *Breaking changes* and a migration note | the next minor |
| Breaks a `@Stable` API of a frozen module, in source or binary | `semver:major` | **not merged** while 2.0 is not under way | 2.0 |

### Avoid the break first

Most changes that look breaking can ship in a minor release. Add the replacement beside the old API, deprecate the
old one with `@deprecated("use X", since = "1.N")`, and leave it in place until 2.0. The patterns, such as an overload
in place of a new parameter, or a `with*` setter in place of a new constructor field, are in
[Changing a Frozen API without breaking it](../reference/compatibility-policy#changing-a-frozen-api-without-breaking-it).
The deletion becomes a line in the [2.0 tracking issue](https://github.com/llm4s/llm4s/issues/3112), not a pull request.

### Parking a real break

A `semver:major` pull request stays open with that label, or is closed with its plan recorded in the [2.0 tracking issue](https://github.com/llm4s/llm4s/issues/3112).
There is no `2.x` branch until 2.0 is planned: such a branch has to take every merge from `main` and quickly
falls behind. When 2.0 starts, `main` becomes 2.0, the deprecated APIs are removed, and the latest 1.x line goes on
from a `release/1.N.x` branch.

### Patch releases come from a release branch

Minor releases come at most about once a quarter, and a release about once a month
([Release cadence](../reference/support-policy#release-cadence)). Most releases in between are patches, and by then
`main` usually has `semver:minor` changes that a patch must not carry. So a line's patches come from its own branch,
created from the minor's tag the first time a patch is needed:

```bash
git switch -c release/1.0.x v1.0.0
git push -u origin release/1.0.x
```

- A fix is merged to `main` first, then cherry-picked to the release branch (`git cherry-pick -x <sha>`, signed off
  with `-s`). A fix that cannot apply to `main`, because the code it fixes is gone, is a pull request against the
  release branch.
- The release pull request (the CHANGELOG section, the support table, the [Pre-tag checklist](#pre-tag-checklist))
  targets the release branch, and the tag `v1.0.1` goes on that branch. Its CHANGELOG section and support table
  update are then brought into `main` as well, so `main` stays the record of every release.
- `mimaReportBinaryIssues` compares a release branch with the same baseline as `main`, so a patch stays binary
  compatible.
- The release workflow accepts only a tag that is the support table's `latest` line
  ([Update the support table](#update-the-support-table)), and deploys the docs built from that tag. A security patch
  to the previous minor, while it is `security-only`, needs that check and the docs deploy changed first.

### What review checks

CI's `mimaReportBinaryIssues` fails a pull request that breaks a `@Stable` type binary-wise. MiMa does **not** catch:

- a source break: a changed default argument, an overload that makes an existing call ambiguous, a new `given` or
  implicit that a wildcard import pulls in, a type parameter's variance;
- a behaviour break: a config key renamed without an alias, a changed default, stored JSON written differently
  ([What the promise covers](../reference/compatibility-policy#what-the-promise-covers)).

The pull request template asks about each of these. A reviewer who finds one relabels the pull request
`semver:major`.

## Release readiness: a MiMa dry run

`mimaBaselineVersion` in `build.sbt` is `Some("1.0.0")` and `mimaBaselineOverrides` is empty, so `sbt mimaReportBinaryIssues` compares every frozen
module with its 1.0.0 artifact ([The Baseline](../reference/api-stability#the-baseline);
[#1281](https://github.com/llm4s/llm4s/issues/1281)); 0.7.0 was the first baseline, and 0.5.0, 0.5.1 and 0.6.0 set none. `scripts/mima-dry-run.sh` was written to do those steps before 0.7.0 existed, against a throwaway version, and still checks the wiring itself (before the baseline moves, or after a change to the MiMa settings):

```bash
scripts/mima-dry-run.sh                 # on JDK 21, from a clean checkout of the commit you want to check
SBT=/path/to/sbt scripts/mima-dry-run.sh --no-negative-control
```

It works in a scratch clone of `HEAD` (uncommitted changes are not included; your working tree is not
touched), sets `mimaBaselineVersion` there, publishes every module to a temporary Maven repository (never
`~/.ivy2`, `~/.m2` or Central), and then, for each frozen module (read from the `mimaFrozen(...)` call sites in
`build.sbt`):

- checks that `mimaPreviousArtifacts` names the published artifact at the module's own baseline, that MiMa resolved `llm4s-<name>_3` and
  compared it (it prints the coordinates and the problem counts: a silent empty baseline would pass), and that
  `mimaReportBinaryIssues` finds nothing;
- handles **per-module baselines**: a module that `mimaBaselineOverrides` gives `Some("X.Y.Z")` is compared
  with a second throwaway version, at which the build is published a second time; one it gives `None` must
  have no baseline at all while the others are checked. `--list-frozen` prints each module's baseline;
- runs a **negative control**: a baseline with two extra classes, one `@Stable` and one `@Experimental`, that
  the code then lacks. MiMa must fail on the `@Stable` one and must not report the `@Experimental` one. Only
  `llm4s-core` is published at the probe version, so its POM names the modules it depends on (`llm4s-media`) at the
  version step 1 published. A failure that is not MiMa's - the probe baseline not resolving - fails the dry run as
  that, never as a control that worked.

It took about three minutes on a laptop with warm caches (between 156 s and 184 s over three runs; an independent run took 175 s). It proves the wiring: the coordinates, the
`_3` suffix, resolution, that the check can fail, and that `@Experimental` types are outside the freeze. It does
**not** prove that any API is compatible with anything: it compares the build with a copy of itself, and the real
check against the baseline, 1.0.0, is `sbt mimaReportBinaryIssues`. It is a manual script,
not a CI job, because it publishes the whole build. `scripts/test-mima-dry-run.sh` tests the script itself
without sbt.

When the baseline moves to a later release: publish it, confirm the frozen artifacts are on Central
([Verify Release](#5-verify-release)), then follow
[Setting and bumping the baseline](../reference/api-stability#setting-and-bumping-the-baseline).

## Troubleshooting

### Release workflow didn't trigger

- Ensure tag starts with `v` (e.g., `v0.3.2` not `0.3.2`)
- Check that tag was pushed: `git push origin v0.3.2`
- Verify workflow status at GitHub Actions page

### Re-triggering a failed release

**Check what actually failed first.** Maven Central is immutable: once `publish` has
succeeded, those coordinates exist forever and cannot be replaced. Re-running a release whose
`publish` step already completed will fail on the existing version, and re-tagging will not
help.

- **Failed before or during `publish`** — nothing was published. Delete and recreate the tag:

  ```bash
  git tag -d v0.3.2
  git push origin :v0.3.2
  git tag v0.3.2
  git push origin v0.3.2
  ```

  Note that deleting a tag that already has a GitHub Release attached leaves the Release
  behind as a draft. Delete it too before retrying, or the recreated tag's `github-release`
  job will skip creation.

- **`publish-kotlin` failed** — the sbt artifacts are live, so do **not** re-tag. `github-release`, `docs` and
  `sbom` wait for `publish-kotlin`, so none of them has run (`docker` has: it needs only `publish`).
  - **If the cause is outside the tagged commit** (a missing or expired secret, a Portal outage, a FAILED
    validation whose reasons the log shows and a Portal-side fix clears), fix it and use **Re-run failed jobs** on
    the run. `publish-kotlin` is safe to re-run at any step: the upload exits 0 without uploading when the version
    is already published or publishing, and follows a deployment an earlier attempt left validating. When it goes
    green, `github-release`, then `docs` and `sbom`, run as usual.
  - **If the fix is to the publishing, not to the code** (the upload rules in `scripts/publish-kotlin-api.sh` or
    `scripts/check-kotlin-publication.sh`, or a step of `.github/workflows/publish-kotlin.yml`), land it on `main`
    and run **Actions → Publish Kotlin API → Run workflow** from `main` with the tag (`gh workflow run
    publish-kotlin.yml -f tag=vX.Y.Z`). It builds the tag's code with `main`'s workflow and scripts; **Re-run failed
    jobs** would use the tag's copies. It does not run `github-release`, `docs` or `sbom`: once it is green, release
    those by hand, as below, skipping what already exists.
  - **If the fix needs a change to the code** (`modules/kotlin-api`, or anything it compiles against), it cannot be
    in version X: the workflow builds the tagged commit, and Maven Central is immutable. Land the fix on `main`;
    `llm4s-kotlin-api` first ships with the next patch version. Version X then stays without it, and its
    `llm4s-bom` still lists `org.llm4s:llm4s-kotlin-api:X`, which will never resolve: a Gradle build that imports
    the X BOM and declares the Kotlin artifact fails, so the X Release notes must say to use the next version for
    Kotlin. `scripts/verify-release.sh X` reports that one miss and nothing else. Release the rest of X by hand,
    in the order the workflow would:

    ```bash
    scripts/verify-release.sh 0.5.0      # every sbt artifact resolves; only llm4s-kotlin-api is missing
    # The GitHub Release (as the github-release job creates it; add --prerelease for a vX.Y.Z-RC1 tag).
    gh release create v0.5.0 --verify-tag --title v0.5.0 --generate-notes
    gh release edit v0.5.0 --notes-file notes.md   # say llm4s-kotlin-api is not in 0.5.0
    # The docs deploy (what the docs job dispatches), once the Release exists.
    gh workflow run pages.yml --ref main -f ref=v0.5.0
    # The SBOMs and licence reports (what the sbom job does), from a clean checkout of the tag, on JDK 21.
    git checkout v0.5.0
    sbt -batch "publishedSboms; licenseReport"
    sbt -batch -error listPublishedArtifacts | grep -E '^(artifact|stub) ' > target/published-artifacts.txt
    scripts/check-sbom.sh target/sboms target/published-artifacts.txt
    gh release upload v0.5.0 target/sboms/*.bom.json target/licences/*.licences.csv --clobber
    ```

    This is the one case where the Release is created by hand ([section 4](#4-do-not-create-the-github-release-by-hand)):
    only after `verify-release.sh` shows the sbt artifacts are on Central.

- **Failed after `publish`** (`github-release`, `docs` or `docker`) — the artifacts are live
  and the release is real. Do **not** re-tag. Re-run the failed job from the Actions UI, or
  cut the next patch version if the failure needs a code change. Re-running `docs` dispatches a
  fresh docs deploy. If `docs` ended "cancelled", a newer deploy usually replaced it (the workflow
  keeps one pending run): check that llm4s.org shows the new version before re-running.

## Version Numbering

Versions are `MAJOR.MINOR.PATCH`, with `versionScheme := early-semver`. What each kind of release may break,
before and after the baseline, is in the [Compatibility Policy](../reference/compatibility-policy#versions).

Current documented version series: 1.1.x. From 1.0.0, semantic versioning: a breaking change to a frozen module
needs a new major version, after a deprecation; a minor release adds, and may change Beta and Experimental APIs with
a migration note; a patch release fixes. Up to 0.7.0, the MiMa baseline, any release, patch included, could carry a
breaking change, listed in the CHANGELOG with a migration note, and 1.0.0 itself still could.
