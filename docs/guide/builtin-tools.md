---
layout: page
title: Built-in Tools
description: "Ready-made agent tools in LLM4S: calculator, date and time, UUID, JSON, files, HTTP, shell and web search, with the bundles and their configuration."
search_title: "Built-in agent tools in LLM4S: files, HTTP, web search"
parent: Tools and MCP
nav_order: 1
grand_parent: User Guide
type: guide
module: llm4s-agent-tools
---

# Built-in Tools
{: .no_toc }

Ready-made tools for agents: a calculator, the date and time, UUIDs, JSON, files, HTTP, a shell and web search.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

The built-in tools live in the `llm4s-agent-tools` module (see
[installation](../getting-started/installation#for-built-in-tools-web-search-http-filesystem-shell)). They depend
on `llm4s-core` only, not on the agent runtime, so they work with plain tool calling through a {% include api.html t="org.llm4s.toolapi.ToolRegistry" %} as well
as with an {% include api.html t="org.llm4s.agent.Agent" %}. Some of them can read your files, call your network or run programs, so decide which ones a model
gets before you register anything: [section 6](#6-safety-what-each-tool-can-do) says what each can do.

What this page says is checked by tests. The bundle tables, the parameter table, the defaults and the safety section
are asserted against the real code by
[`BuiltinToolsGuideSpec`](https://github.com/llm4s/llm4s/blob/main/modules/agent-tools/src/test/scala/org/llm4s/toolapi/builtin/BuiltinToolsGuideSpec.scala).
The snippets are compiled and run there too, with configuration passed in explicitly where a snippet would read
your environment, except the agent snippet, which needs both `llm4s-agent` and `llm4s-agent-tools` and so is run by
[`BuiltinToolsGuideAgentSpec`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/test/scala/org/llm4s/samples/toolapi/BuiltinToolsGuideAgentSpec.scala)
in `samples`. The last snippet, which refers to a tool of yours, is the one exception. If you change the page, change
the specs.

## 1. Pick a bundle

{% include api.html t="org.llm4s.toolapi.builtin.BuiltinTools$" %} builds a set of tools for you. Every method returns a `Result`, because building a tool can fail.

| Bundle | Tools it contains | Reach |
|--------|-------------------|-------|
| `BuiltinTools.coreSafe` | `get_current_datetime`, `calculator`, `generate_uuid`, `json_tool` | None: no files, no network, no processes |
| `BuiltinTools.withHttpSafe()` | the core tools, plus `http_request` | Read-only HTTP |
| `BuiltinTools.withFilesSafe()` | the above, plus `read_file`, `list_directory`, `file_info` | Read-only HTTP and files |
| `BuiltinTools.developmentSafe()` | the above, plus `write_file`, `shell_command` | Files (read and write) and a shell |
| `BuiltinTools.customSafe(...)` | the core tools, plus a tool for each configuration you pass | Exactly what you configure |

Two things are in no bundle: the web search tools ([section 4](#4-web-search)) and `WeatherTool`
([section 7](#7-things-to-know)). You add them yourself.

Start from the smallest bundle that does the job. `customSafe` is the one to use in production, because it forces
you to say what each tool may touch:

```scala
import org.llm4s.toolapi.builtin.BuiltinTools
import org.llm4s.toolapi.builtin.filesystem.FileConfig
import org.llm4s.toolapi.builtin.http.HttpConfig

val tools = BuiltinTools.customSafe(
  fileConfig = Some(FileConfig(allowedPaths = Some(Seq("/srv/agent-data")))),
  httpConfig = Some(HttpConfig.restricted(Seq("api.example.com")))
) // Result[Seq[ToolFunction[_]]]
```

## 2. Register the tools

### With a `ToolRegistry`

```scala
import org.llm4s.toolapi.{ ToolCallRequest, ToolRegistry }
import org.llm4s.toolapi.builtin.BuiltinTools

BuiltinTools.coreSafe.flatMap(ToolRegistry.of).foreach { registry =>

  registry.execute(ToolCallRequest("calculator", ujson.Obj("operation" -> "multiply", "a" -> 6, "b" -> 7))) match {
    case Right(json)  => println(json("result")) // 42.0
    case Left(error)  => println(error.formatted)
  }
}
```

`ToolRegistry.of` returns a `Result`: two tools with the same name are a `ValidationError`.
`ToolFunction.toolDefinitions(registry.tools, strict = true)` gives the tool definitions in the format every client
starts from. `execute` returns
`Either[ToolCallError, ujson.Value]`: a refused or failed call is a `Left` you can read, never an exception. For
example, dividing by zero comes back as `Left(...)` whose `formatted` includes "Division by zero".

### With an `Agent`

```scala
import org.llm4s.agent.Agent
import org.llm4s.toolapi.ToolRegistry
import org.llm4s.toolapi.builtin.BuiltinTools

// `client` is an LLMClient: see Basic Usage for how to create one
val result = for {
  tools <- BuiltinTools.coreSafe
  toolRegistry <- ToolRegistry.of(tools)
  agent <- Agent.builder("calculator-agent", client).withTools(toolRegistry).build()
  state <- agent.run("What is 15% of 850?")
} yield state

result.map(_.answer) // Right(Some("...")) when the run completed
```

`answer` is `None` when the run did not complete (a guardrail blocked it, or it hit the step limit): read `status`
to see why. The runnable version is
[`BuiltinToolsAgentExample`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/agent/BuiltinToolsAgentExample.scala).

## 3. The tools

The names are what the model sees, and the parameters are what it can send. A parameter in **bold** is required:
a call without it comes back as a `Left` naming it. The others have defaults.

| Tool | Bundle | Parameters | What it returns |
|------|--------|------------|-----------------|
| `get_current_datetime` | core | `timezone` (default UTC; any case, so `europe/berlin` is `Europe/Berlin`), `format` (`iso` or `human`: English text; anything else is an error) | `datetime`, `timezone`, `timestamp` (milliseconds), `epochSeconds`, `iso8601` (with the zone in brackets), `rfc3339` (offset only), `components` |
| `calculator` | core | **`operation`** (`add`, `subtract`, `multiply`, `divide`, `power`, `sqrt`, `percentage`, `abs`, `min`, `max`, `modulo`: the remainder, with the sign of `a`), **`a`**, `b` (needed by the two-operand operations) | `expression`, `result`, `formatted` (written out in full, never rounded) |
| `generate_uuid` | core | `count` (1 to 10, default 1), `format` (`standard` or `compact`) | `uuids`: each with `uuid`, `version`, `variant` |
| `json_tool` | core | **`operation`** (`parse`, `format`, `query`, `validate`), **`json`**, `path` (for `query`: `a.b[0]`, `["a.b"]` for a key holding `.` or brackets, a leading `$` for the document) | `success`, `result` (numbers as doubles), `formatted` (numbers exactly as written) |
| `http_request` | http | **`url`**, `method`, `headers`, `body`, `content_type` | `statusCode`, `headers`, `body`, `contentType`, `truncated`, and more |
| `read_file` | files | **`path`**, `start_line`, `max_lines`, `offset`, `encoding` | `path`, `content`, `size`, `lines`, `truncated`, `nextOffset` |
| `list_directory` | files | **`path`**, `max_entries` (1 to 100), `include_hidden` | `entries`, `totalFiles` and `totalDirectories` (of the entries returned), `truncated` |
| `file_info` | files | **`path`** | `exists`, `size`, `sizeHuman`, timestamps, permissions, `isSymlink`, `extension` |
| `write_file` | development | **`path`**, **`content`**, `append`, `encoding` | `path`, `bytesWritten`, `created`, `appended` |
| `shell_command` | development | **`command`** | `exitCode`, `stdout`, `stderr`, `truncated`, `timedOut` |
| `duckduckgo_search` | none | **`search_query`** | `abstract_`, `answer`, `relatedTopics`, and more |
| `brave_web_search` | none | **`search_query`** | web results (`brave_image_search`, `brave_video_search` and `brave_news_search` exist too) |
| `exa_search` | none | **`query`** | results with `title`, `url`, `text`, `highlights`, and more |

`json_tool` queries use dot notation for objects and brackets for arrays: `data.users[0].name`. A path is read to the end: an empty segment (`a..b`), an index that is not a whole number (`a[x]`, `a[-1]`) or an index too large for an `Int` is an error that names the text it stopped at, not a silently shortened query. Every operation refuses a document nested more than 512 levels deep.

### The file tools and the workspace

The built-in file tools read text files on the host, and write them in the development bundle. They do not edit a
file in place, delete, move, search or read bytes, and they will not gain those features in 1.x. An agent that needs
them uses the workspace: `llm4s-workspace-client` keeps the files in a container, and the harness file tools of
`llm4s-agent` work on them through `WorkspaceFileBackend` ([Workspace Sandbox](agents/harness#workspace-sandbox)).

| Feature | Built-in file tools (`llm4s-agent-tools`) | Workspace (`llm4s-workspace-client`) |
|---------|-------------------------------------------|--------------------------------------|
| Where the files are | The host, inside `allowedPaths` | A container |
| Read a text file | `read_file`: the whole file, or a page with `start_line` and `max_lines` | `readFile` with a line range; the harness `read_file` |
| Write or append | `write_file` (development bundle), creating parent directories | `writeFile`, also as a compare-and-set on the file's hash; the harness `write_file` |
| Edit in place | No | `modifyFile` (replace, insert, delete lines, regex replace); the harness `edit_file` |
| Delete | No | `deleteFile` (a file or an empty directory); the harness `delete` |
| List | `list_directory`: one directory, at most 100 entries | `exploreFiles`, recursive with exclusions and a depth; the harness `ls` and `glob` |
| Search contents | No | `searchFiles` (regex or literal, with context lines); the harness `grep` |
| Move, or read and write bytes | No | No |

## 4. Web search

Three search tools are not in any bundle, because each calls a third party and two of them need a key. Their settings
are read from `llm4s.tools.*` with {% include api.html t="org.llm4s.config.ToolsConfigLoader$" %}, then passed to the tool:

```scala
import org.llm4s.config.ToolsConfigLoader
import org.llm4s.toolapi.ToolRegistry
import org.llm4s.toolapi.builtin.BuiltinTools
import org.llm4s.toolapi.builtin.search.DuckDuckGoSearchTool

val registry = for {
  config <- ToolsConfigLoader.loadDuckDuckGoSearchTool()
  search <- DuckDuckGoSearchTool.create(config)
  core   <- BuiltinTools.coreSafe
  toolRegistry <- ToolRegistry.of(core :+ search)
} yield toolRegistry
```

The Brave and Exa tools are built the same way:

```scala
import org.llm4s.config.ToolsConfigLoader
import org.llm4s.toolapi.builtin.search.{ BraveSearchCategory, BraveSearchTool, BraveWebSearchResult, ExaSearchTool }

val brave = ToolsConfigLoader
  .loadBraveSearchTool()
  .flatMap(config => BraveSearchTool.create[BraveWebSearchResult](config, BraveSearchCategory.Web))

val exa = ToolsConfigLoader.loadExaSearchTool().flatMap(config => ExaSearchTool.create(config))
```

Brave also has image, video and news categories. These are the keys, as `llm4s-agent-tools` ships them in its
`reference.conf` (set them in your `application.conf`, or let the environment variable fill them):

| Tool | Key under `llm4s.tools` | Default | Environment variable |
|------|-------------------------|---------|----------------------|
| DuckDuckGo | `duckduckgo.apiUrl` | `https://api.duckduckgo.com/` | `DUCK_DUCK_GO_SEARCH_API_URL` |
| | `duckduckgo.timeout` | `10 seconds` | none |
| | `duckduckgo.maxResults` | `10` (at least 1) | none |
| | `duckduckgo.safeSearch` | `true` | none |
| Brave | `brave.apiKey` | none: required | `BRAVE_SEARCH_API_KEY` |
| | `brave.apiUrl` | `https://api.search.brave.com/res/v1` | `BRAVE_SEARCH_API_URL` |
| | `brave.count` | `5` | `BRAVE_SEARCH_COUNT` |
| | `brave.safeSearch` | `moderate` | `BRAVE_SAFE_SEARCH` |
| | `brave.timeout` | `10 seconds` | none |
| Exa | `exa.apiKey` | none: required | `EXA_API_KEY` |
| | `exa.apiUrl` | `https://api.exa.ai` | `EXA_API_URL` |
| | `exa.numResults` | `10` | `EXA_NUM_RESULTS` |
| | `exa.searchType` | `auto` (or `neural`, `fast`, `deep`) | `EXA_SEARCH_TYPE` |
| | `exa.maxCharacters` | `500` | `EXA_MAX_CHARACTERS` |
| | `exa.timeout` | `10 seconds` (from 1 second to 5 minutes) | none |

`ExaSearchTool.create` rejects an empty API key when it builds the tool, so a missing key is an error at start-up and
not in the middle of a conversation. DuckDuckGo needs no key and is best for definitions, facts and quick lookups,
not for general web search. Whatever the model searches for is sent to the search provider.

## 5. Configure the tools

Each tool that can reach outside the process takes a configuration. The defaults below are what you get when you do
not pass one.

A result goes whole into the next model request, so each tool bounds what it hands the model:
`BuiltinTools.DefaultMaxResultChars` (40,000 characters, as one result of the harness file tools) of a read file
or an HTTP body, cut and marked `truncated`, and half as much of a command's stdout and of its stderr each. A cut
`read_file` result is a page: its `nextOffset` is the `offset` (a character offset into the text, the file's lines
joined with `\n`) to read the next one with, so successive calls read the whole file with no gap or overlap. A cut
HTTP body is not paged: `truncated` says it was cut.
`ReadFileTool.createSafe(config, maxResultChars)` and `HTTPTool.createSafe(config, maxResultChars)` change it.

Build the agent's registry with `BuiltinTools.registry(tools)` rather than `ToolRegistry.of(tools)`, and each
built-in tool declares its `ToolHints`: the core utilities, the read-only file tools, the search tools and an
`http_request` limited to `GET`, `HEAD` and `OPTIONS` are read-only, so `ApprovalMiddleware.unlessReadOnly` asks
only for `write_file`, `shell_command` and an `http_request` that may write. A tool of your own with the same name
keeps `ToolHints.default`. For MCP tool annotations and when the registry trusts them, see [MCP tool hints and
approval](mcp#tool-hints-and-approval).

### Files: `FileConfig` and `WriteConfig`

| Setting | `FileConfig` (read tools) | `WriteConfig` (`write_file`) |
|---------|---------------------------|------------------------------|
| `allowedPaths` | `None`: any path outside `blockedPaths` | **required**: no default |
| `blockedPaths` | `FileConfig.DefaultBlockedPaths`: the platform's system and credential locations (wins over `allowedPaths`; see below) | `WriteConfig.DefaultBlockedPaths`: the same, without the entries that hold `java.io.tmpdir` (`/var` and `/private/var` on macOS) |
| `blockedNames` | `.env`, `.envrc` | `.git`: no write into a repository's `.git` directory or over a worktree's `.git` file |
| `maxFileSize` | 1 MB | 10 MB |
| `followSymlinks` | `false` | not a setting |
| `allowOverwrite` | not a setting | `false` |
| `createDirectories` | not a setting | `true` |

```scala
import org.llm4s.toolapi.builtin.BuiltinTools
import org.llm4s.toolapi.builtin.filesystem.{ FileConfig, WriteConfig }

val tools = BuiltinTools.customSafe(
  fileConfig = Some(FileConfig(allowedPaths = Some(Seq("/srv/agent-data")), maxFileSize = 256 * 1024)),
  writeConfig = Some(WriteConfig(allowedPaths = Seq("/srv/agent-data/out")))
)
```

`write_file` refuses a path under `blockedPaths` or with a component in `blockedNames`, as the read tools do, so with
`developmentSafe(workingDirectory = Some(home))` it cannot write `~/.ssh/authorized_keys`, `~/.npmrc` or a repository's
`.git/hooks/pre-commit`. A path the agent may read but not change goes in `WriteConfig.blockedPaths`. An allowed
directory must exist: `write_file` creates missing parent directories one at a time below an existing directory
inside it, removes them again when the write fails, and never creates the allowed directory itself or its ancestors.
It refuses a target that exists and is not a regular file (a directory, a FIFO, a device).

`write_file` replaces an existing file atomically: it writes a temporary file beside it and renames that over the
original, so a failed or interrupted write leaves the original whole. The replacement keeps the original's owner,
group and permissions (on Windows its owner and ACL), and the write is refused when one cannot be kept or the file is
read-only; setuid, setgid and sticky bits, extended ACLs and extended attributes are not carried over. An append is written in place, and
`maxFileSize` bounds the file's size after the append, not only the appended content. Text that the chosen
`encoding` cannot represent is refused, never written as `?`. In every file tool, an optional argument that is absent
or `null` takes its default, and one of the wrong type (`"append": "true"`) refuses the call.

A path is judged by where it really is: symbolic links are resolved, then that real location is compared with each
allowed or blocked entry (resolved the same way), one path component at a time. The file tools remove `..` as text
first and then open the location they judged. `FileConfig.isPathAllowed`, and the shell tool's path policy, judge the
path as given, and an operating system applies a `..` that comes after a link in one of two ways: POSIX (Linux, macOS)
follows the link first, so `link/..` is the parent of the link's target, while Windows removes `..` as text first, so
`link/..` is the directory holding the link. The check reads the path both ways, on every platform, and allows it
only when both locations are allowed. So with `data/l -> data/a/b`, `data/l/../x.txt` is allowed (`data/a/x.txt` or
`data/x.txt`), and `data/l/../../x.txt` is refused even on Linux, where it means `data/x.txt`, because on Windows it
is `x.txt` beside `data`; spell such a path without the `..` after the link. `/srv/agent-data`
covers `/srv/agent-data/notes.txt` but not `/srv/agent-data-secret`, and a link inside an allowed directory that leads
outside it is refused, for reading, listing and writing alike. A link that cannot be resolved (a dangling link) is
refused. Before anything is looked up, the path's spelling is checked: with `allowedPaths` set, a path spelled outside
every entry (as configured or as resolved) is refused, even where a link would lead back inside, and a Windows UNC or
device path (`\\host\share\x`, `\\?\`, `\\.\`) is refused unless an allowed entry is on that share, because
looking it up would open an SMB session to a host the model chose. `followSymlinks = false` (the default) additionally refuses a path that is itself a link when reading or
listing; it does not decide whether a link may lead out of the allowed area, which is always refused. The tools open
the resolved path; a directory swapped for a link between the check and the open is a race this narrows and does not
close. A hard link inside an allowed directory to a file elsewhere is that file under an allowed name, which no path
check can tell apart, so `read_file` refuses a regular file with other hard links and `write_file` refuses to append to
one, where the file system reports link counts (Linux, macOS; not Windows); `allowHardLinks = true` on `FileConfig` or
`WriteConfig` turns this off. A replace writes a new file, so it never changes a file the link shared; it refuses a file
with a setuid, setgid or sticky bit, which the replacement could not keep, and keeps the DOS hidden and system flags. On macOS `/var` is a link to `/private/var`, so the default blocklist's `/var` also blocks the temporary
directories under `/private/var/folders`.

The default blocklist, `FileConfig.DefaultBlockedPaths`, depends on the platform the JVM runs on:

| Platform | System locations | Under the user's home, besides the common entries |
|----------|------------------|----------------------------------------------------|
| Linux and other POSIX | `/etc`, `/var`, `/sys`, `/proc`, `/dev`, `/boot`, `/root`, `/run` | `.local/share/keyrings` |
| macOS | `/etc`, `/var`, `/sys`, `/proc`, `/dev`, `/private/etc`, `/private/var`, `/Library/Keychains` | `Library/Keychains` |
| Windows | `C:\Windows`, `C:\ProgramData\Microsoft\Crypto`, `C:\ProgramData\ssh` | `_netrc`, `NTUSER.DAT`, and under `AppData`: `Roaming\Microsoft\Credentials`, `Local\Microsoft\Credentials`, `Roaming\Microsoft\Protect`, `Roaming\Microsoft\Crypto`, `Roaming\gcloud`, `Roaming\gnupg`, `Roaming\GitHub CLI`, `Roaming\postgresql` |

The common entries under the home directory (`user.home`) are `.ssh`, `.gnupg`, `.aws`, `.azure`, `.config/gcloud`,
`.kube`, `.docker`, `.config/gh`, `.netrc`, `.git-credentials`, `.pgpass`, `.password-store`, `.npmrc`, `.pypirc`,
`.m2/settings.xml`, `.m2/settings-security.xml`, `.ivy2/.credentials` and `.sbt/.credentials`, plus shell and REPL
histories (`.bash_history`, `.zsh_history`, ...), `.vault-token`, the Terraform, Cargo, Gradle
(`.gradle/gradle.properties`), RubyGems, 1Password, Helm, rclone, OCI, pip, Poetry, Composer, NuGet, Yarn and
container-registry credentials, and the browser profiles (Chrome, Chromium, Brave, Edge, Firefox, Thunderbird, and
Safari on macOS) in each platform's location; `FileConfig.defaultBlockedPaths` in the source is the full list. The
other users' home directories beside the user's own (in `/home`, `/Users` or `C:\Users`) are blocked whole, as they
are when the list is first used. `blockedNames` (default `.env`, `.envrc`) blocks a file name wherever it is: a path
with a component equal to one, or to one followed by `.` and a suffix (`.env.local`), is refused. Tool descriptions
write the home directory as `~` in blocked and allowed paths and the working directory, and other users' homes as
`/home/* (other users)`, so they carry no account name. A blocked entry is
matched without regard to case (`/ETC/hosts` is inside `/etc`), as a case-insensitive file system such as the macOS
and Windows defaults requires. A Windows installed on a drive other than `C:` is not covered: add its directory, as
in `FileConfig(blockedPaths = FileConfig.DefaultBlockedPaths :+ "D:\\Windows")`. A blocklist cannot name every
sensitive file, so it is defence in depth: set `allowedPaths` to the directories the agent needs.

`developmentSafe(workingDirectory, fileAllowedPaths)` reads only inside `workingDirectory` when you give one, and
anywhere outside the blocklist when you do not. It writes inside `fileAllowedPaths` and the working directory, and it
**does** allow overwriting. The default `fileAllowedPaths` is `BuiltinTools.DevelopmentScratchDirectory` (when it could be made), a new
directory in `java.io.tmpdir` that only the user running the JVM can open, made once per JVM, rather than the shared
`/tmp`.

`read_file` reads at most `maxFileSize` bytes of a file, however large it reported itself when it was opened, from the
file it checked (a link swapped in for it is not followed). With `start_line` (1-based) or `max_lines` it reads those
lines one at a time, so a page of a file larger than `maxFileSize` can be read; the page holds at most `maxFileSize`
characters. `max_lines` and `start_line` below 1 are refused. `list_directory` leaves out a child the policy refuses
(a blocked `.ssh` in a listed home directory is not described), reads the directory once, keeping only the first
`max_entries` names, and skips an entry removed while it is listed. `file_info` describes the location it checked:
with `followSymlinks = false` a link is described as itself (no permissions of its own), and `isSymlink` is right
either way.

The default blocklist includes `/var`, which on macOS is where the system temporary directory lives
(`/var/folders/...`): a file there is refused even if you put its directory in `allowedPaths`.

### HTTP: `HttpConfig`

| Setting | Default |
|---------|---------|
| `allowedMethods` | `GET`, `HEAD` |
| `allowedDomains` | `None`: any domain that is not blocked |
| `blockedDomains` | `localhost`, `127.0.0.1`, `0.0.0.0`, `::1`, the cloud metadata hosts and `169.254.169.254` |
| `blockInternalIPs` | `true` |
| `followRedirects` | `false` |
| `redirectSafeHeaders` | `Accept`, `Accept-Language`, `Accept-Encoding`, `User-Agent`, `Content-Type` (only with a re-sent body): the only caller-set headers a redirect carries to another origin |
| `timeout` | 30 seconds, for the whole call: connecting, every redirect hop and reading the body |
| `maxResponseSize` | 1 MiB: at most this many bytes of the body are read; the rest is never read, and `truncated` is `true`. The model is handed at most 40,000 characters of the body (`HTTPTool.createSafe(config, maxResultChars)`), also marked `truncated` |

`HttpConfig.restricted(Seq("api.example.com"))` allows only those domains and their subdomains. A leading `www.` is
ignored only when comparing the exact host: an entry `www.example.com` admits `example.com` and `www.example.com`,
not every subdomain of `example.com`. `HttpConfig.withWriteMethods()` adds
`POST`, `PUT`, `DELETE` and the rest, and `HttpConfig.unsafe` also turns the address checks off: use that only in a
sandbox.

### Shell: `ShellConfig`

| Setting | Default |
|---------|---------|
| `allowedCommands` | none: an empty list allows nothing |
| `workingDirectory` | the process's own |
| `timeout` | 30 seconds |
| `maxOutputSize` | 20,000 characters of stdout and of stderr each |
| `environment` | none: extra variables, set on top of the environment the command receives |
| `inheritedEnvironment` | `PATH`, `LANG`, `LC_ALL`, `TERM`, `TZ` and `SystemRoot` (those that exist); `development()` passes the whole environment |
| `pathPolicy` | none: the file-like arguments of a command are not checked (`readOnly()` refuses `/proc`, `/sys` and `/dev`, off Windows) |

`ShellConfig.readOnly()` allows `ls`, `cat`, `head`, `tail`, `pwd`, `echo`, `wc`, `date`, `whoami`, `which` and
`file`, with `/proc`, `/sys` and `/dev` refused as arguments off Windows (`ShellConfig.ReadOnlyBlockedPaths`), so
`cat /proc/<pid>/environ` cannot read the JVM's environment. Windows has no such paths, so there the list is empty (#4035). `ShellConfig.readOnlyWithin(policy)` is the same list with the working directory and every file-like argument
held to a `FileConfig` by its `isPathAllowed` (the rule above, with a `..` after a link read both the POSIX and the
Windows way).

The program is started by the absolute path found for it, never by its bare name: on POSIX the first absolute `PATH`
entry outside the working directory that holds an executable of that name, on Windows the system directory, the
Windows directory and then `PATH`, for `<name>.exe` or `<name>.com`. The JVM's own working directory, a relative or
empty `PATH` entry and the command's working directory are never searched, and the `PATH` the command inherits keeps
only the entries searched, so a `git` written into the working directory is not run in place of the real one. On
Windows this means `npm`, `mvn`, `gradle` and `sbt`, which are `.cmd` launchers, are not found: list their full path.
Output is decoded as UTF-8, and `truncated` is set whenever output past `maxOutputSize` was dropped. On Windows an
unquoted `\` is kept as a path separator rather than read as an escape. `ShellConfig.development()` adds `git`, `sbt`, `make`, `npm`, `grep`, `find`, `cp`, `mv`, `rm` and more:
read the next section before you use it.

## 6. Safety: what each tool can do

A tool call is a request from a model, and a model can be wrong, confused or steered by text it read. Pick the
bundle by what you would be willing to let it do unsupervised.

| Bundle | A model given it can |
|--------|----------------------|
| `coreSafe` | compute, read the clock, make UUIDs and parse the JSON it is given. Nothing leaves the process. |
| `withHttpSafe()` | all of the above, and fetch pages from the public internet with `GET` and `HEAD`: your server's IP address is the one the remote site sees. |
| `withFilesSafe()` | all of the above, and read files: by default any the process can read outside the blocklist (`/etc`, `/var`, ...), so set `allowedPaths`. |
| `developmentSafe()` | all of the above, and write files, and run any program on the allowlist, which for `development()` is most of a developer's toolbox. |

What the controls do, and where they stop:

- **HTTP** refuses methods outside `allowedMethods`, `PATCH` always (`HttpURLConnection` cannot send it), a body
  unless the method is `POST`, `PUT` or `DELETE`, an argument of the wrong type (a `body` that is an object, a
  `headers` value that is not a string),
  a scheme other than `http` and `https`, any domain outside
  `allowedDomains`, `localhost`, loopback, the cloud metadata addresses, and private ranges such as `10.x`, `172.16.x`
  and `192.168.x` (and their IPv6 counterparts, such as unique-local `fc00::/7` and IPv6 forms that carry a private
  IPv4 address, and every other range the IANA special-purpose registries mark as not globally reachable, such as
  `240.0.0.0/4`, `192.0.0.0/24` and IPv6 outside `2000::/3`), all before sending a request. Redirects are not followed
  unless you turn that on; when they are, each hop is checked again, and from the first hop that leaves the original
  scheme, host and port (so a downgrade from `https` to `http` counts), and on every hop after it, only the headers on
  `redirectSafeHeaders` go with the request: every other header the model set, such as `X-Api-Key` or
  `X-Auth-Token`, is dropped, and a credential header (`Authorization`, `Cookie`, a name that redaction treats as
  sensitive, plurals such as `X-Api-Keys` included, or one ending in `token` or `key`) is dropped even if you list it. A `303` is followed with a `GET`, and a method a redirect rewrites is
  checked against `allowedMethods` again. A hop that drops the body (a `301` or `302` after a `POST`, `PUT` or
  `DELETE`, or a `303`), on either origin, sends no `Content-Type`, neither a caller-set header nor the tool's own `content_type`. An IPv6 address
  inside a global prefix is not judged by the IPv4 address its interface identifier may embed (ISATAP-style
  `...:5efe:a.b.c.d`), so such an address is allowed whatever IPv4 address it names. `timeout` bounds the whole call, so a
  server that answers a byte at a time cannot hold the tool past it. A `TIMEOUT` releases the caller, not the
  request: one already sent may still be delivered and acted on (a `POST` is not rolled back), and a DNS lookup cannot
  be interrupted (`InetAddress.getAllByName` waits for the system resolver), so the tool's worker thread may outlive
  the deadline by up to the resolver's own timeout, typically a few seconds per attempt as `/etc/resolv.conf` or the
  OS sets it ([#1734](https://github.com/llm4s/llm4s/issues/1734)). The address check resolves the host name, and
  the connection then resolves it again, so a domain whose DNS answer changes in between (DNS rebinding) can pass the check with a public address and connect to a private one. The request still
  goes out from your network, so do not give it to a model that handles untrusted text next to credentials or
  internal services the server can reach; where that matters, also block private ranges at the network level, for
  example with an egress proxy or firewall.
- **Files**: `allowedPaths` and `blockedPaths` judge the real location of a path (links resolved, compared one
  component at a time), so a link cannot lead out of an allowed directory and a sibling that shares a name prefix is
  not inside it. Treat them as a containment check on the file tools, not as a sandbox: the check and the open are
  two steps, which this narrows and does not close, and the shell tool is a separate matter (below). Allow one
  directory made for the agent, and when the files matter, run the process as a user that cannot read anything
  else, or in a container.
- **Shell**: the command is split into words and started directly, **without a shell**. `&&`, `;`, `|`, `>` and
  `$VAR` reach the program as ordinary text and are not interpreted, and only the first word is checked against
  `allowedCommands`. That stops a command from chaining into another one. It does not limit what an allowed
  program does:
  - `readOnly()` is an allowlist of program names, not read-only execution. Its programs only read in ordinary use,
    but most options are passed through unchecked: `date -s` sets the clock when the process is allowed to. The
    options that write a file, run a program or read one the command does not name are refused (`file -C`, `-m`,
    `-M` and `-f`, `date -f` and `-r`, `wc --files0-from`, and, for an allowlist that adds `sort`, `sort -o`,
    `--output`, `-T`, `--temporary-directory`, `--compress-program` and `--files0-from`, plus on Windows, where
    `sort` may be `sort.exe`, `sort -t` and the `/O` and `/T` switches) in every spelling: anywhere in a cluster of
    short options, with the value attached or not (`-bC`, `-Mmagic`, `-roout`), but not inside the value of
    `sort -t` (`sort -to` sets the separator to `o`), under any abbreviation of the long form
    (`date --fil`), with or without `=value`, after a `--`, which an option taking an argument can consume, and
    whatever the case of the program's name or a Windows `.exe` (`FILE -C`, `file.exe -C`)
    ([#1723](https://github.com/llm4s/llm4s/issues/1723)).
    `cat`, `head` and `tail` can read any file the process can read, **so the file settings above do not apply to the
    shell** unless you use `ShellConfig.readOnlyWithin(policy)`, which holds the working directory and each file-like
    argument to that rule, judged as the program will hand it to the OS (a `..` after a link is read both as POSIX
    applies it, at the link target's parent, and as Windows does, at the directory holding the link, and both must
    be allowed). A value attached to a flag is checked the same way, since the program may open it: the value after
    `=` of a long option (`grep --file=x`) and every tail of a short-option cluster (`grep -fx`, `grep -ifx`), so a
    link out of the allowed directory, a blocked file or `..` cannot be passed that way
    ([#1723](https://github.com/llm4s/llm4s/issues/1723)). Which options take a value is not modelled, so text that
    happens to name such a file (`grep -e..`) is refused too. A value that is one plain path component (no `/` or
    `\`, not `.` or `..`, nothing Windows reads specially such as `:`, a trailing `.` or space, or a device name)
    costs one lookup, whether anything is in the working directory under that name: if nothing is, it cannot be a
    link, and the policy is applied to its spelling with no further lookup, which is exactly the full check's verdict;
    if something is, it is resolved in full. No limit on the length of a file name is assumed. The cost of the checks
    is bounded per command: an argument longer than 4096 characters is refused, each distinct path is checked once,
    and a command whose checks would take more than 20000 file-system lookups (one per plain component, two per
    component of a path resolved in full) is refused as too costly to check, rather than holding the agent for
    minutes before the command starts (the shell `timeout` covers only the command's run). A hard
    link to a file outside passes, as it does for the file tools. A command that walks directories itself (`ls -R`,
    `grep -r`, `find`) is checked only at the path it starts from.
  - On Windows, a character a program may receive as a different ASCII character is refused, with or without a path
    policy ([#1766](https://github.com/llm4s/llm4s/issues/1766)). A program that reads its command line in an ANSI
    code page gets each argument converted with "best fit", so `..／..／secret` (U+FF0F) reaches it as `../../secret`,
    `¥` and `₩` as `\` on the Japanese and Korean code pages, and `-ｏ` as `-o`, past checks that read the argument
    as one plain name or no option. An argument, the working directory and an `environment` value are refused when
    they hold a character a common ANSI code page (874, 932, 936, 949, 950, 1250 to 1258) best-fits to an ASCII
    character other than a letter or digit, any best-fitted character in an argument starting with `-` or `/`, or a
    character the host's own ANSI code page cannot hold. Accented letters such as `é` stay allowed in an operand when
    that code page holds them. POSIX hosts are unchanged.
  - On a Windows host whose ANSI code page is double-byte (932, 936, 950), an argument holding a character whose
    second byte is 0x5C, the byte of `\` (`表` and `十` on 932, `功` on 950), is refused when the JDK puts it in quotes
    ([#1807](https://github.com/llm4s/llm4s/issues/1807)): `a 表` reaches the command line as `"a 表"`, whose bytes
    end `5C 22`, and a program that splits its command line byte by byte reads `\"` as a literal quote and splits the
    arguments after it differently. The JDK quotes an argument holding a space or whitespace character, `"`, `<`, `>`,
    `&`, `|` or `^`; `表.txt` stays allowed.
  - `development()` is not a sandbox: `sbt`, `make`, `npm`, `git`, `find` and `env` can run arbitrary programs, so a
    model given it can do anything the process can.
  - The started program receives a scrubbed environment: only `PATH`, `LANG`, `LC_ALL`, `TERM` and `SystemRoot`
    (those that exist) plus whatever you put in `environment`, so provider API keys in your process's environment do
    not reach it. `development()` passes the whole environment through, because build tools need it.
- **Search** sends the query text to the search provider.

A reasonable starting point for an agent that answers questions about some documents is `customSafe` with
`fileConfig` set to one dedicated directory, no `writeConfig`, no `shellConfig`, and `httpConfig` set to the domains it
needs. Add the shell only for a developer's own machine.

## 7. Things to know

- **Failures are values.** A refused call returns a `Left`. The message names the reason: for example `Access denied:
  path '...' is not allowed`, `HTTP method 'POST' is not allowed. Allowed: GET, HEAD`, `SSRF_BLOCKED: domain '...' is
  not allowed`, `DNS_FAILURE: the name '...' could not be resolved` (not a refusal: a typo, or a resolver that may
  answer next time) or `Command 'rm' is not allowed`. An HTTP response is decoded in the charset its `Content-Type`
  names, a `gzip` body is decompressed, a `HEAD` or error with no body has an empty `body`, a repeated header keeps
  every value (joined with `, `), and a body that is not text (an image, a PDF, bytes invalid in the charset) is
  not decoded: `binary` is `true` and `body` is empty. The registry hands the message back to the model, so it can try
  something else.
- **`WeatherTool` is a demo.** It lives in `org.llm4s.toolapi.tools`, returns the same fixed reading (sunny, 22.5)
  for every location and calls no weather service. Use it to see tool calling work, not for weather.
- **The search tools check their configuration when built**: an `https` URL, a non-empty key (Brave, Exa), a
  positive timeout, Brave's `safeSearch` as `off`, `moderate` or `strict` and its `count` from 1 to the endpoint's
  maximum (20 for web search). A response is read at most 4 MiB, and the whole call within its timeout. Brave sends no
  `Accept-Encoding`. DuckDuckGo flattens grouped related topics and drops those without text before taking
  `maxResults`. A `BraveSearchConfig`, `DuckDuckGoSearchConfig` or `ExaSearchConfig` passed as `config` replaces the
  loaded settings, `timeout` included; it is not merged with them.
- **The shell lists are POSIX programs.** `readOnly()` and `development()` name programs such as `ls` and `cat`, so
  on Windows give `ShellConfig` a list of your own.
- **A call with a missing parameter is a `Left`.** For example `calculator` without `a` comes back as an error that
  names the parameter, and nothing runs.

## 8. Your own tools

The built-in tools are built with `ToolBuilder`, the same way you build yours, and they register in the same
`ToolRegistry`. Build your tool, then add it to the sequence:

```scala
// myTool: a ToolFunction you built with ToolBuilder
val registry = BuiltinTools.coreSafe.flatMap(core => ToolRegistry.of(core :+ myTool))
```

[Build Your Own Tool](custom-tools) walks through writing one: the `Schema` DSL, reading arguments, returning
errors and testing it. See [Agents](agents/#agent-with-tools) for how a tool is used in a run, and
[Error Handling](error-handling) for working with the `Result` these methods return.

## Related

- [Agents](agents/): running tools in an agent loop, with guardrails
- [Error Handling](error-handling): `Result[A]` and `LLMError`
- [`BuiltinToolsExample`](https://github.com/llm4s/llm4s/blob/main/modules/samples/src/main/scala/org/llm4s/samples/toolapi/BuiltinToolsExample.scala):
  every bundle in a runnable sample
