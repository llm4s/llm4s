---
layout: page
title: Security Reference
description: "The LLM4S threat model: data flow, trust boundaries, what is redacted, and known risks such as key leakage, prompt injection and SSRF with mitigations."
search_title: "LLM4S security reference: threat model and mitigations"
parent: Reference
nav_order: 16
type: reference
---

# Security Reference

This document covers the threat model, trust boundaries, known risks, and mitigations for LLM4S.

## Data Flow Overview

The per-module inventory of what leaves the process, where it goes and what is kept, with residency
settings and erasure, is in the [Data Protection guide](../guide/data-protection).

```
User Input ──► Agent ──► LLM Provider (API key in header)
                │              │
                ▼              ▼
           Tool Registry   LLM Response
                │
                ▼
         Tool Outputs ──► Agent (fed back into conversation)
                │
                ▼
         Memory Stores (SQLite / Postgres / In-Memory)
```

**Sensitive data in transit:**
- API keys travel in `Authorization` headers to provider endpoints
- User prompts and LLM responses may contain PII
- Tool outputs (HTTP responses, file content, search results) are untrusted

## Trust Boundaries

| Boundary | Trust Level | Notes |
|----------|-------------|-------|
| User input | **Untrusted** | May contain prompt injection attempts |
| LLM responses | **Untrusted** | Model can be manipulated by injected content |
| Tool outputs | **Untrusted** | External HTTP responses, file reads, shell output |
| Provider API errors | **Untrusted** | Error bodies may echo back API keys |
| Memory store reads | **Semi-trusted** | Content was written by the agent but may originate from user or tools |
| Config / environment | **Trusted** | Read at startup via `Llm4sConfig` |

## What llm4s redacts

Every credential llm4s holds is a `Secret`, registered when it is created; a provider section's credential-named headers are registered when the section is read. A header is credential-named when its name, ignoring case and punctuation, is one the redaction treats as sensitive in any text (`Authorization`, `Cookie`, `x-api-key`, a name ending in `secret`, ...) or ends in `token` (`X-Proxy-Token`, `PRIVATE-TOKEN`). The value of a header with any other name (`X-Gateway-Auth`) is not registered, so an error in which a server repeats it can show it. A registered credential is removed by exact match, whatever the syntax around it, from the error messages, exchange logs and other diagnostic text llm4s builds, store errors included. Every string field of every trace event is scrubbed the same way before any tracing backend sees it; trace content gets this layer only, since prompts and tool output are what tracing exists to show. Your own log lines are not scrubbed. The forms covered are the raw value, its JSON-escaped form, its URL-encoded form and its Basic base64 form. Values under 8 characters are not registered. Runtime tokens (exchanged or workload-identity tokens) are kept for one rotation, so the previous token is still masked after a refresh.

Redaction is layered ([design](https://github.com/llm4s/llm4s/blob/main/docs/superpowers/specs/2026-10-15-layered-redaction-design.md), [#1932](https://github.com/llm4s/llm4s/issues/1932), [#1965](https://github.com/llm4s/llm4s/issues/1965)). Every diagnostic text goes through layer A first, then through B1 if it parses as a JSON object or array, and through B2 otherwise:

| Layer | Applies to | Promise |
|---|---|---|
| **A. Known secrets** | All diagnostic text, and every trace event | **Guaranteed.** llm4s never emits a credential it holds, in any of the forms above, whatever the syntax around it. |
| **B1. Structure** | JSON llm4s holds (request and response bodies a client logs), and text that parses as JSON | **Exact.** The value under every sensitive key is masked at any depth: a string or number becomes `"[REDACTED]"`, an array or object keeps its shape with every leaf masked. The output is valid JSON of the same shape. Every other string is free text, and goes through B2 (or B1 again if it holds JSON). |
| **B2. Free text** | Text that is not JSON: error bodies, stderr, exception messages | **Best effort, failing toward masking.** It may over-mask, and its output need not be valid JSON. |

The sensitive keys are names such as `password`, `api_key`, `x-api-key`, `client_secret`, `access_token`, `token`, `Authorization`, `Cookie` and their plurals (`api_keys`), compared without case, `_` or `-`; `max_tokens` and `next_page_token` are not sensitive.

B2 makes only these promises:

1. **Sensitive keys.** A value that follows a sensitive key name and a `:` or `=` is masked up to the end of its segment. A segment ends at a newline, at the end of the enclosing string literal, or at `&`, `;` or `,` outside quotes; a value that opens with a quote runs to its closing quote, and one that opens with a bracket to its matching bracket. The rule applies to the text as written and to each level of its backslash escapes (`\"`, `\u0022`, `\n`, ...) up to a depth of 6. Beyond that depth the rest of the enclosing literal is masked, or the rest of the text if there is none.
2. **Token detectors.** Every match of a known token shape is masked: `sk-…`, `sk-ant-…`, `AIza…`, `pa-…`, Langfuse keys, `AKIA…` and `ASIA…`, `sk-or-v1-…` (OpenRouter), `xai-…`, `gsk_…` (Groq), `pplx-…` (Perplexity), GitHub tokens (`ghp_…`, `github_pat_…`, ...), JWTs and PEM private keys, plus `Bearer`/`Basic` tokens, the password of a URL's userinfo, and signed-URL and OAuth query parameters (`key`, `sig`, `X-Amz-Signature`, `code`, ...).
3. **Nothing else is promised.** A shape outside these clauses is a candidate for a new detector, not a defect.

A body longer than 128 KiB is redacted only in a 64 KiB prefix (`safeBody`); since B2 masks a value still open at the end of its input, the prefix shows nothing that redacting the whole body would hide. `sbt redactionCorpus` reports leaks per layer over a generated corpus (zero for A and B1).

Limits:
- Bedrock credentials stay inside the AWS SDK; llm4s never holds the signed header.
- In a multi-tenant process the registry is process-wide, so one tenant's secret may be masked in another tenant's output. This is harmless over-masking.
- Configured keys are never evicted, so a process that registers very many distinct keys (per-tenant BYOK, say) grows the registry, and rebuilds its matcher on each new key; only runtime tokens are bounded (4096).

## Known Risks and Mitigations

### 1. API Key Leakage in Logs and Error Messages

**Risk:** A provider's error response body may contain or echo back the API key. If that body is forwarded into an `LLMError.message`, the key leaks into application logs.

**Mitigation (implemented):**
- `HttpErrorMapper.sanitize()` runs `Redaction.redact()` on the raw provider error body before constructing any `LLMError`: layer A, then B1 or B2 (above).
- `Redaction.scala` and `SecretPatterns.scala` (`org.llm4s.util`, internal) maintain the canonical set of credential regexes used across the codebase; `org.llm4s.agent.guardrails.patterns.SecretPatterns` in `llm4s-agent` publishes them as the `SecretType`s of `SecretLeakGuardrail`.
- Provider `ProviderConfig` `toString` implementations mask API keys with `***`.

**Residual risk:** A secret llm4s does not hold, in free text, under no sensitive key and matching no detector, is not redacted (B2's contract, above).

### 2. Prompt Injection via User Input

**Risk:** A malicious user prompt attempts to override system instructions, extract the system prompt, or manipulate the agent into performing unintended actions.

**Mitigation (implemented):**
- `PromptInjectionDetector` is an `InputGuardrail` with 6 attack categories: instruction override, role manipulation, system prompt extraction, jailbreak, code injection, and data exfiltration.
- Three sensitivity levels (High / Medium / Low) and three actions (Block / Fix / Warn).

**Residual risk:** Novel or obfuscated injection patterns that do not match the regex library may bypass detection. Regex-based detection is a defence-in-depth layer, not a guarantee.

### 3. Indirect Prompt Injection via Tool Outputs

**Risk:** A malicious web page, file, or API response returned by a built-in tool (HTTP, search, file read) contains instructions that hijack the agent when fed back into the conversation.

**Mitigation (partial):**
- No automatic output-side injection guardrail is applied to tool results by default. This is by design: the LLM provider's safety filters and the application's output guardrails are the primary defence at the response layer.
- Operators can add a custom `OutputGuardrail` that inspects tool results before they are appended to the conversation.

**Recommended practice:** For high-security deployments, apply `PromptInjectionDetector` as an output guardrail over tool result strings before passing them back to the agent.

### 4. Server-Side Request Forgery (SSRF) via HTTP Tool

**Risk:** The built-in `HTTPTool` could be directed to internal network addresses, cloud metadata endpoints (169.254.169.254), or loopback addresses.

**Mitigation (implemented):**
- `HttpConfig.blockInternalIPs = true` by default; `NetworkSecurity.validateHostname()` resolves DNS and refuses a resolved IP that is loopback, link-local (including `169.254.0.0/16` and `fe80::/10`), private (RFC 1918 for IPv4, unique-local `fc00::/7` and the deprecated site-local `fec0::/10` for IPv6), multicast, unspecified or in `0.0.0.0/8`, as well as the cloud metadata address, the documentation ranges (RFC 5737; `2001:db8::/32`, `3fff::/20`), carrier-grade NAT (`100.64.0.0/10`), benchmarking (`198.18.0.0/15`, `2001:2::/48`), IPv6 discard-only (`100::/64`), Teredo (`2001::/32`), local-use NAT64 (`64:ff9b:1::/48`), the deprecated IPv4-compatible form (`::/96`), reserved `240.0.0.0/4` with the broadcast address `255.255.255.255`, the IETF protocol assignments `192.0.0.0/24`, the deprecated 6to4 relay anycast `192.88.99.0/24`, every IPv6 address outside global unicast `2000::/3` (among them the SIIT form `::ffff:0:0:0/96`, the dummy prefix `100:0:0:1::/64` and SRv6 `5f00::/16`) and the non-global part of `2001::/23` (#1734). An IPv6 address that carries an IPv4 address - IPv4-mapped (`::ffff:0:0/96`), NAT64 (`64:ff9b::/96`) and 6to4 (`2002::/16`) - is refused when the IPv4 address it carries would be. The globally reachable entries of the IANA special-purpose registries (AS112, AMT, the PCP and TURN anycast addresses, ORCHIDv2, drone remote ID) are allowed.
- `HttpConfig.DefaultBlockedDomains` blocks `localhost`, `127.0.0.1`, `0.0.0.0`, `::1`, `metadata.google.internal`, `metadata.internal`, and `169.254.169.254` by hostname.
- Redirects are NOT followed by default (`followRedirects = false`). When enabled, each redirect hop is individually re-validated against the SSRF filter.
- From the first redirect hop that leaves the original request's origin - a different scheme, host or port, so a downgrade from `https` to `http` counts - and on every later hop, including one that returns to the original origin, only the caller-set headers on `HttpConfig.redirectSafeHeaders` are sent (default `Accept`, `Accept-Language`, `Accept-Encoding`, `User-Agent`, and `Content-Type` with a re-sent body). Every other header - `Authorization`, `Cookie`, `Proxy-Authorization`, `X-Api-Key`, `X-Auth-Token` and whatever else a model put in the call - is dropped, and a credential header (one of those three, a name core's redaction treats as sensitive, plurals such as `X-Api-Keys` included, or one ending in `token` or `key`) is dropped even if the allowlist names it (#1734). A hop that drops the body (`301`/`302` after a `POST`, `PUT`, `PATCH` or `DELETE`), on either origin, sends no `Content-Type`, neither a caller-set one nor the tool's `content_type` parameter.
- An IPv6 address inside a global unicast prefix is not judged by an IPv4 address embedded in its interface identifier (ISATAP-style `...:5efe:a.b.c.d`); only the prefixes listed above are decoded.
- The SSRF check resolves the host with `InetAddress.getAllByName`, which cannot be interrupted: at the deadline the caller is released, but the worker thread stays in the lookup until the system resolver answers or times out.
- `HttpConfig.timeout` bounds the whole call: name resolution, connecting, every redirect hop and reading the body. A server that sends a byte at a time cannot hold the tool past it; the call fails with a `TIMEOUT:` error.
- Only `GET` and `HEAD` methods are allowed by default (read-only).

**Residual risk:** DNS rebinding attacks (where a hostname resolves to a public IP during validation but a private IP at connection time) are not explicitly mitigated at the Java `HttpURLConnection` level for the HTTP tool. The RAG loaders (`UrlLoader`, `WebCrawlerLoader` and its robots.txt fetch) are: they ask a `UrlPolicy` for the approved addresses and connect to one of them, with the original `Host` header and, for `https`, SNI and certificate check against the original host ([document loaders](../guide/document-loaders#ssrf-protection), #2724).

### 5. SQLite Journal Files

**Risk:** SQLite creates a journal file (`.db-journal`) alongside the database file during write transactions. If the database is stored in a predictable path, this temporary file may expose partial conversation history. If WAL mode were enabled (`PRAGMA journal_mode=WAL`), additional `.db-wal` and `.db-shm` files would also be created — but `SQLiteMemoryStore` uses SQLite's default DELETE journal mode, so only `.db-journal` applies.

**Mitigation:**
- `SQLiteMemoryStore` path is chosen by the application developer. Use a path under a directory with restricted permissions (e.g., `chmod 700`).
- For ephemeral use, use `SQLiteMemoryStore.inMemory()`, which opens the database at `":memory:"` itself — no files are created.
- Delete the `.db-journal` file alongside the database file when decommissioning a store.

### 6. Workspace Sandbox Escapes

**Risk:** the workspace runner's `executeCommand` lets an agent run programs inside the workspace. A program on the
allowlist can do more than its name suggests: `find -exec` and `git -c alias.x='!cmd' x` run other programs,
`find -delete` and `git clean` delete files, `sort -o` and `uniq in out` write them, `cp -L` and `chmod -L` follow
links out of the workspace, and any path argument can name a file outside it
([#1715](https://github.com/llm4s/llm4s/issues/1715)).

**Mitigation (implemented):**
- Only the client that started the container can reach the runner
  ([#3046](https://github.com/llm4s/llm4s/issues/3046)). Its port is published on `127.0.0.1` only. Every WebSocket
  handshake must carry a random per-container token (`LLM4S_RUNNER_TOKEN`), compared in constant time, and a
  handshake with an `Origin` header (a browser's) is refused. A container's runner exits once no client has been
  connected for its idle timeout, and the client removes the container on stop, on a failed start and at JVM exit
  ([#3053](https://github.com/llm4s/llm4s/issues/3053)). See
  [Who can reach the runner](workspace-sandbox#who-can-reach-the-runner).
- Every check below applies to both ways a command reaches the runner: a direct `executeCommand`, and the WebSocket
  protocol that `ContainerisedWorkspace` uses, which until [#1756](https://github.com/llm4s/llm4s/issues/1756) ran the
  raw command string through `sh -c` with the client's environment and skipped all of them. Both now share one
  function that checks the command and builds its process, and refuse with the same codes.
- The command is split into words and started directly, without a shell, and shell metacharacters (`&`, `|`, `<`, `>`,
  `^`, `;`, `` ` ``, `$`, `%`) are refused in every word. Its standard input is the null device.
- The executable must be a bare name in `WorkspaceSandboxConfig.allowedCommands`; a path to an executable is
  refused. What is enforced is decided by the runner's environment alone. `WORKSPACE_SANDBOX_PROFILE` picks the
  profile: unset, the runner uses `permissive`, whose list is `ReadWriteCommands` (`ReadOnlyCommands` plus `cp`, `mv`,
  `rm`, `mkdir`, `touch`, `chmod`, `copy` and `move`); `locked` (`shellAllowed = false`) refuses every command; an
  unknown name stops the runner. `WORKSPACE_EXTRA_COMMANDS` adds bare program names to the profile's list (set by
  `ContainerisedWorkspace`'s `extraAllowedCommands`); a shell, an interpreter (`python`, `node`, `awk`, `java`,
  `scala`, ... and every `python*`, `pypy*`, `jython*`, `lua*`, `ipython*`, `bpython*` or `jupyter*` name), a
  Python front-end or notebook tool (`pydoc`, `papermill`, ...), a package or project runner (`npx`, `uv`, `poetry`,
  `conda`, ...), a launcher such as `env`, `xargs` or `setsid`, the dynamic loader (musl's `libc.musl-*.so.1`
  too), `sed` and editors that run a command, a scheduler, a Windows program that runs another
  (`regsvr32`, `forfiles`, `msbuild`, ...), the cmd.exe built-ins `call` and `start`, or a `.bat` / `.cmd` batch file
  cannot be added, and with the `locked` profile no name can ([#1761](https://github.com/llm4s/llm4s/issues/1761),
  [#1805](https://github.com/llm4s/llm4s/issues/1805), [#1845](https://github.com/llm4s/llm4s/issues/1845)). That denylist is a speed bump, not a boundary - GTFOBins and
  LOLBAS list hundreds of programs that run another through an option - and an added program has no per-program
  option rules beyond those for `tar`, `zip`, `rsync`, `scp` and `sftp` (which also refuse rsync's daemon mode, sftp's
  batch file, and a `tar` or `rsync` argument naming another host's file), so **adding one means trusting it to run any
  code** - add only what the agent needs. `ReadOnlyCommands` is the field default, for a `WorkspaceSandboxConfig` constructed directly. The
  workspace client has no sandbox setting of its own. On Windows, built-ins such as
  `echo`, `dir`, `type`, `copy` and `move` run through `cmd.exe /d /c` (no AutoRun command), after the forbidden-character check and the
  checks below.
- Each program's arguments are checked (`ARGUMENT_NOT_ALLOWED`): options that delete, write, run another program,
  read a list of file names or follow symbolic links are refused (`find -delete`/`-exec`/`-fprint`/`-L`, `sort -o`,
  `wc --files0-from`, `ls -L`, `grep -R`/`-S`, `cp -L`/`-H`/`-s`, `chmod -L`/`-H`), `uniq` takes at most one operand,
  `hostname` none, and `git` runs only read subcommands (`status`, `log`, `show`, `diff`, `ls-files`, `ls-tree`,
  `grep`, `blame`, `rev-parse`, listing `branch`) with no global option bar `--version`, `--no-pager` and a few
  harmless ones, and without `--output`, `--ext-diff`, `--textconv`, `--show-signature` or `grep -O`. Every argument
  is scanned, including those after `--`; short options are matched inside clusters and long options under any
  abbreviation.
- Every path argument, and the working directory, must really lie inside the workspace (`PATH_ESCAPE_ATTEMPT`):
  it is resolved the way the kernel resolves it, following symbolic links component by component. For `cp`, so are
  the names it will write, since `cp` writes through a link it finds there, and a recursive `cp` refuses a destination
  directory that holds a link leading outside. On POSIX, an `rm` or `unlink` operand or an `mv` source that names a
  symbolic link itself (no trailing `/`, no `rm -r`) is judged by the directory holding it, so a link out of the
  workspace can be removed or renamed without touching what it points to. An `mv` or `cp` of several sources runs one
  operation after another while every path is checked before the first, so it is refused (`ARGUMENT_NOT_ALLOWED`)
  when one of its paths goes through a name another source's operation creates, replaces or removes, or when `mv`
  moves the working directory: `mv sub/l l/secret.txt .` would otherwise move a relative link to where it points out
  and then move a file in through it ([#1776](https://github.com/llm4s/llm4s/issues/1776)). An argument longer than
  4096 characters, or a command whose paths need more than 20000 lookups, is refused rather than walked.
- `environment` may set only locale and display variables (`ENVIRONMENT_NOT_ALLOWED`), so `GIT_*`, `PAGER`,
  `LD_PRELOAD`, `PATH` and `HOME` cannot redirect a program.
- On Windows, a character a program may receive as a different ASCII character is refused
  ([#1766](https://github.com/llm4s/llm4s/issues/1766)): a program that reads its command line in an ANSI code page
  gets it converted with "best fit", so `..／..／outside` (U+FF0F) would reach it as `../../outside`, `¥` (U+00A5) and
  `₩` (U+20A9) as `\`, `-ｏ` as `-o`, past checks that read UTF-16 (the "WorstFit" research). An argument or the
  working directory (`ARGUMENT_NOT_ALLOWED`), or an environment value (`ENVIRONMENT_NOT_ALLOWED`), holding a character
  that a common ANSI code page best-fits to ASCII punctuation, a space or a control character, any best-fitted
  character in an argument starting with `-` or `/`, or a character the host's ANSI code page cannot hold is refused.
  The shell tool (`ShellTool`) applies the same rule. See
  [Workspace sandbox](workspace-sandbox#on-windows).
- On a Windows host whose ANSI code page is double-byte (932, 936, 950), an argument the JDK puts in quotes is refused
  (`ARGUMENT_NOT_ALLOWED`) when it holds a character whose second byte is 0x5C, the byte of `\`
  ([#1807](https://github.com/llm4s/llm4s/issues/1807)): `"a 表"` ends in the bytes `5C 22` on code page 932, which a
  program splitting its command line byte by byte reads as an escaped quote, so the arguments after it split
  differently. The shell tool applies the same rule; `表.txt`, which the JDK does not quote, stays allowed.
- The program is started by an absolute path the runner found itself, never by its bare name
  ([#1790](https://github.com/llm4s/llm4s/issues/1790)): on Windows the system directory, the Windows directory, then
  `PATH` (`<name>.exe`, then `<name>.com`); on POSIX `PATH`. It never searches the runner's current directory, which
  `CreateProcess` searched before the system directory, nor an empty or relative `PATH` entry, which the JDK read from
  the command's working directory, nor anything inside the workspace, so a `git.exe` or `cat` an agent wrote cannot
  run in place of the real one. A program found only there is refused (`EXECUTABLE_NOT_ALLOWED`); built-ins run
  through the system directory's `cmd.exe`. On Windows the allowlist matches names ignoring case and a `.exe` /
  `.com` extension, so an entry `sort.exe` gets `sort`'s rules.
- `git` cannot be made to run a program by its repository ([#1721](https://github.com/llm4s/llm4s/issues/1721)),
  whether the agent wrote the configuration or the repository arrived with it. Every `git` the runner starts reads no
  system or global configuration or attributes (`HOME` and `XDG_CONFIG_HOME` are an empty directory the runner owns),
  may use no transport (so no lazy fetch of a partial clone, `core.sshCommand` or credential helper), and gets `-c`
  overrides that switch off `core.fsmonitor`, hooks (`core.hooksPath`), `diff.external`, `log.showSignature` and
  `gpg.*.program`, submodule recursion and implicit bare repositories, plus `--no-ext-diff`, `--no-textconv` and
  `--ignore-submodules=all` where the subcommand takes them, and `log.diffMerges=separate` and an empty
  `merge.default`, so `-m` never re-merges a merge commit. Filter, diff and merge drivers are named by attributes, so
  the runner lists the repository's configuration just before the command and blanks every driver it defines; a
  configuration it cannot account for (an include, a configured hook, a driver name that is not printable ASCII)
  refuses the command (`GIT_CONFIG_NOT_ALLOWED`), and `git status -v`, whose staged diff runs textconv drivers, and
  `git log` / `show` `--remerge-diff` and `--diff-merges`, which re-merge and run a merge driver, are refused
  (`ARGUMENT_NOT_ALLOWED`). Writes into `.git` - in any spelling a file system may take for it, and through a
  link - are refused: `writeFile` / `modifyFile` with `PATH_NOT_ALLOWED`, any program other than the read-only ones
  with `ARGUMENT_NOT_ALLOWED`.
- The runner normally runs in a Docker container, an additional OS-level boundary.

**Not covered:**
- A repository that arrives in the workspace with a `.git/config` `core.worktree`, a `.git/commondir` or a
  `.git/objects/info/alternates` still points git at files outside; git reads them but runs nothing from them. A
  program added with `WORKSPACE_EXTRA_COMMANDS` that writes files without naming them (a script, an archive tool) can
  still write into `.git`, which git then reads without running what it names. The runner lists a repository's
  configuration just before running git, so a concurrent command that swaps in another repository between the two is
  not seen.
- `diff -r` follows symbolic links it meets inside the tree it walks, and no portable option stops it.
- A link that the read-write list moves or copies to another depth (`mv a/b/rel rel`) can come to point outside.
  Path arguments through it are refused, in the same command or a later one, and a later recursive `cp` into its
  directory is refused, but the runner does not remove the link itself (the agent can, with `rm rel`).
- A program added with `WORKSPACE_EXTRA_COMMANDS` that makes links or unpacks an archive (`ln`, `tar`, `unzip`) is not
  modelled: its arguments are checked, not the link text it writes, the names in an archive, or a later argument
  that goes through a name an earlier operation of the same command made.
- The checks run before the program starts; a link made at a checked name by a concurrent command is not seen.
  Windows `copy` has the path rule but not `cp`'s destination checks.
- A path rule cannot tell a path from text, so an argument or option value that is absolute or climbs out with `..`
  is refused even when it is text: a `grep` pattern `/api` (write `[/]api`), `git log --grep=/x`. A relative value
  without `..` (`--since=2024/01/01`, `--exclude=*/target/*`) and `sort -t/` run.

**Recommended practice:** use the `locked` profile, or `ReadOnlyCommands`, unless the agent needs more. Leave `git`
out of `allowedCommands` when the agent can also write files and the repository's configuration matters. Do not
give the workspace credentials or network access that an escaped process could exploit. See
[Workspace sandbox](workspace-sandbox#command-policy).

### 7. Dependency CVEs

**Risk:** Third-party dependencies may contain published CVEs.

**Mitigation (implemented):**
- Dependabot is configured (`.github/dependabot.yml`) to scan GitHub Actions workflows weekly and flag outdated dependencies.
- Scala Steward (`.github/workflows/scala-steward.yml`, configured by `.scala-steward.conf`) opens weekly pull requests for outdated sbt dependencies, sbt plugins, sbt itself and the Scala version. Neither tool raises security alerts for sbt dependencies; they keep versions current, which is what keeps published fixes flowing in.
- The `secret-scan.yml` workflow prevents committed secrets from reaching the repository.

**Recommended practice:** Review the Scala Steward pull requests promptly (they show what is behind), and check the National Vulnerability Database (NIST) for the libraries llm4s depends on.

### 8. Supply chain of the build (OpenSSF Scorecard)

**Risk:** A compromised or retagged GitHub Action, or an over-privileged workflow token, can tamper with the build or
the release, which holds the PGP and Sonatype secrets.

**Mitigation (implemented,
[#2306](https://github.com/llm4s/llm4s/issues/2306)):** `.github/workflows/scorecard.yml` runs
[OpenSSF Scorecard](https://scorecard.dev/viewer/?uri=github.com/llm4s/llm4s) on every push to `main`, weekly and when
a branch-protection rule changes, publishes the result and uploads the findings to the repository's
code scanning alerts. Every workflow declares a read-only top-level `permissions:` block, with wider grants only on
the jobs that need them, and every third-party action is pinned by full commit SHA with its version as a comment,
which Dependabot keeps current. `scripts/check-workflow-security.sh` (Quick Checks) fails a pull request that breaks
either rule; see *Workflow security* in [CONTRIBUTING.md](https://github.com/llm4s/llm4s/blob/main/CONTRIBUTING.md#workflow-security).

[![OpenSSF Scorecard](https://api.scorecard.dev/projects/github.com/llm4s/llm4s/badge)](https://scorecard.dev/viewer/?uri=github.com/llm4s/llm4s)

The badge lives on this page rather than in the root `README.md`, which is kept unchanged.

**Baseline** (the published result of 2026-11-08): **6.0 / 10**. The live score is at the link above. Where each
scored check stands, with its baseline score:

| Check | Baseline | Status |
|---|---|---|
| Token-Permissions | 10 | Addressed: read-only top level in every workflow; writes only on jobs (release publishing, Pages deploy, the star-history commit, PR comments). |
| Pinned-Dependencies | 9 | Addressed: every action is pinned by SHA. The one finding of the baseline, the `Ollama Integration` job's `curl ... \| sh` install, is replaced by the `ollama/ollama` image as a service container pinned by digest. Dependabot does not update service images, so that digest is bumped by hand. The finding left after that, the `npm install lunr@2.3.9` in `scripts/test-check-site-search.sh`, is an `npm ci` from the lock file in `scripts/site-search-test`, which pins it by integrity hash. |
| Dangerous-Workflow, Dependency-Update-Tool, Security-Policy, License, Maintained, CI-Tests, Binary-Artifacts, Contributors | 10 | Already in place (the one `pull_request_target` workflow only comments and checks out no PR code; Dependabot and Scala Steward, `SECURITY.md`, MIT, no checked-in binaries). |
| Code-Review | 1 | Scorecard counts changesets approved by a reviewer other than the author: 4 of the last 30. Requiring an approving review (Branch-Protection below) raises it. |
| Vulnerabilities | 0 | The 12 advisories are in two lock files outside the published library: the frozen 1.0 docs' `site/frozen/Gemfile.lock` (`addressable`, `concurrent-ruby`) and the MCP reference test server's `modules/it/mcp-reference-server/package-lock.json` (`body-parser`, `fast-uri`, `ip-address`, `qs`, `zod`). Not yet addressed; the published artifacts' dependencies are scanned separately, by `dependency-scan.yml` (OSV-Scanner over each module's SBOM). |
| Branch-Protection | 0 | Needs an admin (see *Repository settings* in `MAINTAINERS.md`): require pull-request reviews (one approval, dismiss stale approvals), the required status checks (`All Tests Pass`, `Check DCO sign-off`, `TruffleHog Secret Scan`), no force pushes or deletions on `main`, and apply the rules to administrators. Scorecard reads the full settings only with a fine-grained admin token, which this repository does not give it, so some points stay unscored. |
| Signed-Releases | 0 | Tracked separately (signed releases and provenance). Artifacts on Maven Central are PGP-signed; Scorecard looks for signatures or provenance attached to the GitHub Release. |
| CII-Best-Practices | 0 | No bestpractices.dev entry yet. The evidence for each passing criterion, and what is unmet, is in [OpenSSF Best Practices](best-practices). |
| SAST | 0 | Not addressed: Scorecard counts CodeQL or a similar analyser on every PR; CodeQL's Scala support (via the Java extractor of compiled code) would add a full build to each PR. Scalafix and the review checklist below cover part of it. |
| Fuzzing | 0 | Not addressed deliberately: Scorecard recognises OSS-Fuzz, ClusterFuzzLite or language-native fuzzers (Go, Rust, ...), none of which covers Scala. Parsers that take untrusted input (`Redaction`, the workspace command policy) are covered by their unit tests instead. |
| Packaging | 10 | Scorecard recognises the publishing workflow (`release.yml`, to Maven Central). |

### 9. File Tool Path Policy

**Risk:** the built-in file tools (`read_file`, `list_directory`, `file_info`, `write_file`), and the shell tool's
file arguments under `ShellConfig.readOnlyWithin`, could read credentials or system files outside what the agent
needs: through a symbolic link, a path that shares a name prefix with an allowed one, a differently cased spelling, or
a platform whose sensitive locations the default blocklist did not name
([#1408](https://github.com/llm4s/llm4s/issues/1408)).

**Mitigation (implemented):**
- A path is judged by its real location: every symbolic link resolved, `..` read both the POSIX and the Windows way,
  and compared one path component at a time with each allowed and blocked entry, itself resolved the same way. The
  tools open the location they judged.
- The default `FileConfig.blockedPaths` is `FileConfig.DefaultBlockedPaths`, per platform: on Linux `/etc`, `/var`,
  `/sys`, `/proc`, `/dev`, `/boot`, `/root` and `/run`; on macOS the first five, `/private/etc`, `/private/var` and
  `/Library/Keychains`; on Windows `C:\Windows`, `C:\ProgramData\Microsoft\Crypto` and `C:\ProgramData\ssh`; and on
  each the SSH, GnuPG, cloud CLI (AWS, Azure, Google Cloud, Kubernetes, Docker, GitHub), `.netrc`, git, PostgreSQL,
  password-store and package-registry credentials under the user's home, the GNOME keyring on Linux, the login
  keychains on macOS, and the Credential Manager and DPAPI stores and `NTUSER.DAT` on Windows. The full list is in
  the [built-in tools guide](../guide/builtin-tools#files-fileconfig-and-writeconfig).
- Blocked entries are matched without regard to case or Unicode normalisation, as the case-insensitive default file
  systems of macOS and Windows require. Allowed entries are not, since matching more there would allow more.
- Tool descriptions write the user's home directory as `~`, so the account name is not sent to the model provider.

**Residual risk:** a blocklist cannot name every sensitive file, and `allowedPaths = None` (the default) still allows
everything else the process can read. Set `allowedPaths` to the directories the agent needs, and run the process as a
user, or in a container, that cannot read anything else. A Windows installed on a drive other than `C:` needs its
directory added. A hard link is not contained, and a directory swapped for a link between the check and the open is
a race the check narrows and does not close.

## Security Checklist for PR Authors

Before merging code that touches provider clients, tool implementations, or memory stores:

- [ ] Does the change log or surface any `String` that could contain an API key without first passing it through `Redaction.redact()`?
- [ ] Does a new tool implementation make outbound network calls? Ensure it uses `HttpConfig` with SSRF protection enabled.
- [ ] Does a new tool consume untrusted external content and feed it back into the conversation? Document the indirect injection risk.
- [ ] Does the change store data to disk? Ensure the file path is not predictable and document cleanup requirements.
- [ ] Are new environment variables or secrets introduced? Update `Llm4sConfig` and ensure they are masked in `toString`.
