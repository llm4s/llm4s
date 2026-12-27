# Reviewer checklist

This is for an agent reviewing an llm4s PR for `pr-queue-review`. Go through the general checks for every PR, then the sections for each kind of change the diff contains. Green CI proves only what CI runs, so every item here is one CI does not settle on its own. For each finding, confirm it in the code, with a concrete failing input or interleaving where you can. Answer an item with "n/a" when the diff does not touch it.

Run commands from the llm4s checkout. Read the code at the PR head (`git fetch origin pull/N/head:refs/remotes/pr/N`, then `git show pr/N:<path>`); a worktree is needed only to build or run something.

**Green CI** means the newest run on the head SHA, not the checks rollup. The rollup keeps the failed "All Tests Pass" of a draft-time or cancelled first run beside a green rerun. Check with `gh run list --commit <sha> --workflow CI`.

## Every PR
- **Existing threads.** Read what is already on the PR: inline threads (`gh api --paginate repos/llm4s/llm4s/pulls/N/comments`), review bodies, where Codex posts (`gh api repos/llm4s/llm4s/pulls/N/reviews`), and conversation comments (`gh pr view N --comments`, which cannot be combined with `--json`). An unresolved Codex or maintainer finding blocks approval until it is fixed or has a reasoned reply. Report each finding's state.
- **Issue fit.**
  - Read the linked issue. Every item it lists is done, or the PR says which ones are not; `Fixes #N` closes the issue whatever the PR covers.
  - The issue is the author's: assigned to them, or claimed by them in a comment (good-first-issues ask contributors to "comment to claim"). Check `gh issue view N --json assignees,comments`. If someone else assigned or claimed it first, report it. The takeover rule: an assignment older than two weeks with no comments or PR; a claim comment's date does not count.
  - The issue asked for this work. A PR on a maintainer-filed issue it claimed is requested work, however many the author has open. Report a PR with no linked issue, or on an issue nobody asked a contributor to do.
- **Collisions.** Find open PRs touching the same files: `gh pr list --limit 100 --json number,files --jq '.[]|select([.files[].path]|any(test("<path regex>")))|.number'`. Find the queue with `bash .claude/skills/epic-p0-sweep/scripts/queue.sh`, relative to the checkout that has the skills. Look for another PR on the same issue, PRs editing the same files, and two PRs claiming the same schema migration version (both stores number upgrades in sequence). Name each collision and the order the PRs must merge in.
- **Scope.** Unrelated edits, formatting churn or reverted files are findings.
- **Security.** Check every PR, whoever the author is:
  - a file path from input that can leave its root (`..`, symlinks, absolute paths);
  - a URL from input fetched without the SSRF guard;
  - a shell command built from input;
  - untrusted content (tool output, documents, web pages) reaching a prompt unfenced;
  - an API key, token or message content in a log line, exception message, trace or durable event (keys are logged by source path only);
  - `.github/` changes, especially `pull_request_target`, new secrets use or `permissions:`;
  - a new dependency or resolver (licence, maintenance, does it belong in that module).
- **Conventions CLAUDE.md sets that scalafmt and scalafix do not check:**
  - `Result` rather than a throw;
  - newtypes at public boundaries (`ModelName`, `ProviderId`, `BaseUrl`, `ToolCallId`, ...);
  - `FiniteDuration` and `Instant`, never a raw `Int`/`Long` with the unit in its name, never `Duration`;
  - PascalCase constants;
  - no `sys.env` and no `ConfigFactory.load()`.

## Semver level (every PR)
Assess the level from the code, not from the box the author ticked in the PR template. The policy is `docs/reference/release.md`, "Merging after 1.0"; the frozen modules are those calling `mimaFrozen` in `build.sbt` (core, openai, openai-compatible, anthropic, gemini, ollama, agent).

| The PR | Level |
|---|---|
| Fixes a bug, or changes docs, tests, samples, the build or `private[llm4s]` code | `patch` |
| Adds a public API, an overload, a config key, or deprecates something | `minor` |
| Changes released `@Experimental` code, or released code in a Beta or Experimental module, in a way that breaks existing user code (by the same tests as the Source breaks list below) | `minor`, and the changelog fragment needs `breaking:` front matter and a migration note |
| Breaks a `@Stable` API of a frozen module, in source, binary or behaviour (`docs/reference/compatibility-policy.md`, "What the promise covers"; release.md's "What review checks" relabels a behaviour break major) | `major`: never merged before 2.0 |

MiMa fails a binary break in CI. Look for what it misses:
- **Source breaks:** a changed default argument, an overload that makes an existing call ambiguous, a new `given` or implicit that a wildcard import pulls in, a type parameter's variance, a new abstract member on a trait users implement, a removed or renamed case. These are **not** breaks under `docs/reference/compatibility-policy.md`:
  - A new case in a type listed under "Sealed types that may gain a case" (`ContentPart`, `LLMError`, `TraceEvent`, `AgentStatus`, ...). A new case in a `@Stable` sealed type or enum *not* in that table is a source break.
  - A new field in a growth-safe class (private constructor, companion `apply`, `with*` setters). Positional patterns are excluded from the promise ("What the promise covers"). What the policy asks for, per gain: a Migration Guide line, the old `apply` kept as an overload, and the new arity in `PositionalPatternsGainFields` (`modules/scalafix-rules`). Missing ones are findings, but they don't make the PR major.
- **Behaviour breaks:** a config key renamed without an alias, a changed default value, stored JSON or rows written differently, an error that used to be a `Right`, a refusal that used to succeed.
- Code that is not in a release can change freely, including in breaking ways, and needs no `breaking:` line; the PR is still `minor` if it adds API. Check against the latest release tag, `T=$(git tag -l 'v[0-9]*' --sort=-v:refname | head -1)`: `git show $T:<path>` shows the released signature, and fails when no file is at that path. Code moved between modules keeps its package, so grep `git grep <TypeName> $T` before calling a type new. Other tags (`docs-*`) are not releases.

Check the changelog fragment against the level. A `breaking:` line is required for every row-3 change. A PR that edits an existing fragment must still have a `breaking:` line covering what it adds. A missing one is a finding.

Breaks reach users through other APIs too: grep the Java facade (`modules/java-api`) and `modules/kotlin-api` for the changed type.

When the change is `major`, the verdict is REQUEST CHANGES. The body shows how to avoid the break, using the patterns in `docs/reference/compatibility-policy.md` ("Changing a Frozen API without breaking it"):
- add the new API beside the old;
- deprecate the old with `@deprecated("use X", since = "1.N")`;
- use an overload instead of a new parameter, and a `with*` setter instead of a new constructor field.

If the break is unavoidable, the PR is parked: labelled `semver:major` and left open, or closed with its plan recorded in the 2.0 tracking issue (#3112).

## Public API (a frozen module: grep `mimaFrozen` in `build.sbt`)
MiMa catches binary breaks only. Also check:
- **No source break or behaviour change to a `@Stable` member.** Replacing one means adding the new API beside it, `@deprecated("use X", since = "<version>")` on the old, a *Deprecated* changelog line and a migration note.
- **Every new top-level public type is annotated.** `@Stable` or `@Experimental`, and public only if it must be: public is a promise for the whole of 1.x.
- **No third-party types in public signatures,** and no implicit a wildcard import would pull in.
- **Growth-prone case classes** (CLAUDE.md lists them) keep the pattern:
  - `final case class X private (...)`, a companion `apply` with the defaults, and `with*` setters;
  - adding a field keeps the previous `apply` as an overload without defaults;
  - the type's row in `PositionalPatternsGainFields` (`modules/scalafix-rules`) is updated, and the migration guide has a line.
- **Kotlin.** A changed Scala API that `modules/kotlin-api` uses: grep it. Its Gradle build is outside sbt, so `sbt test` never compiles it.
- **Changelog.** A breaking change in a Beta or Experimental module has `breaking:` front matter linking its `docs/reference/migration.md` note.

## Stored formats
A change to a type inside stored messages, checkpoints, durable events, the exchange log or a store's tables needs both of these:
- a test pinning the old JSON or rows, written against the old code first;
- an upgrade path for existing data: a schema migration and its test, or a reader that accepts the old form.

Ask for both if either is missing. Durable events carry no message content (CLAUDE.md, Streaming Events).

## Tests: does CI run them, and would they fail?
- **The tests run in CI.** A new spec runs only if its module is in a coverage leg (`.github/coverage-legs.json`, by sbt project id; for example, `memory` is in the `core` leg) or `TEST_MODULES` (`.github/workflows/ci.yml`). The quickest proof is the log: `gh run view --job <coverage-leg job id> --log | grep '<SpecName>:'`.
  - A suite that reads `docs/` is tagged `@org.llm4s.tags.DocsSpec`, and its module is in `docsTestProjects`.
  - A suite that reads another module's file has a `READS` entry in `scripts/ci-changes.sh`.
  - Platform-sensitive behaviour (paths, permissions, processes, SQLite files, line endings, temp files) is covered by `project/PlatformTests.scala`.
  - A timing or growth check is tagged `PerformanceTest`, and keeps one untagged hang guard.
- **The tests would fail on a regression.** Confirm an assertion turns red on the regression the issue names. For a spec of pure functions, tracing the mutation through the code by hand is enough. For stateful, concurrent or database code, run it against the mutated or pre-fix code. A claim in the PR body that the author tried this is not evidence: check it.
- **The tests are deterministic.** No sleeps for ordering, no wall clock, no default locale or timezone (restore any `Locale.setDefault`), no temp-file leaks. Non-ASCII literals are written as `\uXXXX` escapes, or checked as precomposed: an editor can silently decompose them.
- **Database-backed stores:**
  - the Integration Tests job ran on the head, and its log names the suite: it was not skipped;
  - a concurrency test really sets up its interleaving: its waits match only the statement they mean;
  - run against the pre-fix code, a concurrency test fails every time, not some of the time.
- **Integration suites** live in `modules/it`, with exactly one tier tag.

## Placement (CLAUDE.md, Architecture rules)
- **Core:** no vendor SDK, observability, JDBC, parsing or speech dependency, and no import of `org.llm4s.agent` or `org.llm4s.assistant`.
- **Providers:** a provider is a descriptor in its own module plus a `META-INF/services` entry, never an edit to shared files, and has an `Llm4s<Name>ModuleSpec` on `ProviderModuleChecks`. An OpenAI-compatible provider tries config alone, then a dialect.
- **A new module** has all six steps under "Adding a module": coverage floor and codecov, changelog and docs, the `docs` project, `hooks/pre-commit`, an `it` tier tag, and the aggregates.
- **A tracing backend** stays in its own module: no new `TracingMode` case object in core.

## Docs and changelog
- **Changelog.** A fragment in `changelog.d/<area>/<issue>.md`, 1–2 lines; a fix to unreleased work edits that issue's fragment instead. Samples and test-only PRs usually add none.
- **Docs pages.** Each page has a 50–170 character `description`, and an issue the page calls not done yet is in `cites_open_issues`. A spec copying a page's code uses `guide-block` markers. Run `scripts/check-docs.sh` when docs change.

## Report
Per PR:
- the verdict: APPROVE, NITS-ONLY or REQUEST CHANGES;
- the full head SHA reviewed;
- the semver level (patch, minor or major), with a one-line reason; for minor, the API added or the Experimental code changed;
- what you ran, with results;
- findings as file:line, the failure scenario and the fix;
- for REQUEST CHANGES, a ready-to-post body (specific, polite, no `@` mentions).

Mark each finding "blocking" or "nit".
