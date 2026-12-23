---
layout: page
title: The Agent Harness
description: "The LLM4S agent harness: file backends and file tools, the workspace sandbox, todos, skills, instruction memory and the harness profile."
search_title: "Agent harness in Scala: files, sandbox, todos, skills"
nav_order: 15
parent: Agents
grand_parent: User Guide
type: guide
module: llm4s-agent
---

# The Agent Harness
{: .no_toc }

Files, a sandboxed workspace, a plan, skills and instructions for a long-running agent.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Harness File Backends

The harness keeps an agent's files in a `FileBackend` (`org.llm4s.agent.harness`): thread state
(`StateFileBackend`, the default), a long-term store (`StoreFileBackend`, for `/memories/`), several at
once (`CompositeBackend`), files the application ships, read-only (`StaticFileBackend`: mount it at `/app`
and point `SkillsConfig.withSources` and `InstructionsConfig.withPaths` there, since on state files only a tool
call writes a file), a directory of the host (`HostFileBackend`), or one chosen per run
(`FileBackend.resolved`). Each backend declares the locks its mutations hold, replays its external
effects through `ReplayGuard`, and enforces its own size limits. A `StoreFileBackend` is as shared as its
`LongTermStore`: `InMemoryLongTermStore` is one process's, and `PostgresCheckpointer.longTermStore()` is every
machine's ([long-term memory on the same database](postgres-checkpointer#long-term-memory-on-the-same-database)).

`HostFileBackend.open(root, lockDirectory)` exposes a trusted directory as `/`
([design §4.40](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.40-host-file-backend.md)).
It is the root's only writer: it holds an OS lock on the root until `close()`, and any other open of
the same root, or of one inside or around it, in this process or another, is refused with
`HostRootInUse`. Give every process on the host one `lockDirectory`, outside every root, on a local
file system that nothing prunes. It refuses symbolic links, files with other hard links, mounts beneath
the root and volumes that make 8.3 short names; on Windows, which reports no hard-link counts, pass
`allowUncheckedIdentity = true` only for a root with no hard links. It is not a security boundary:
never give it a root an untrusted process can write, and run untrusted commands in the workspace
sandbox.

A root that is a project checkout holds files the agent should not see or change: pass
`excluded = Seq(VPath("/.env"))` to `open` to hide a path and everything beneath it from every
operation and listing, and `readOnly = Seq(VPath("/.git"))` to refuse writes, edits and deletes
beneath a path while still reading it. Both compare without regard to case or Unicode normalisation.

The backend holds the root's lock until `close()`, so give it a managed lifetime: one that closes it
however the work ends. Until it is closed, every other open of the root is refused.

```scala
import org.llm4s.agent.graph.tool.ToolSet
import org.llm4s.agent.harness.{FileTools, HostFileBackend}
import java.nio.file.Path
import scala.util.Using

HostFileBackend.open(Path.of("/srv/project"), Path.of("/var/lib/myapp/llm4s-locks")).flatMap { opened =>
  Using.resource(opened) { project => // closed when the block ends, whether it succeeds or fails
    for {
      tools  <- ToolSet.of(FileTools(project)*)
      agent  <- Agent.builder("coder", client).withToolSet(tools).build()
      result <- agent.run("Summarise README.md")
    } yield result
  }
}
```

An application that keeps an agent for longer keeps the backend beside it, and closes it when it shuts
the agent down.

## Harness File Tools

`FileTools(backend)` gives the model seven tools over any `FileBackend`: `ls`, `read_file`,
`write_file`, `edit_file`, `delete`, `glob` and `grep` ([design §4.32](https://github.com/llm4s/llm4s/blob/main/docs/design/typed-agent-runtime/4.32-stage-3-slice-f1-filesystem-tools.md)).

```scala
import org.llm4s.agent.graph.tool.ToolSet
import org.llm4s.agent.harness.{FileToolLimits, FileTools, StateFileBackend}

for {
  tools <- ToolSet.of(FileTools(StateFileBackend(), FileToolLimits(maxResultChars = 20000))*)
  agent <- Agent.builder("coder", client).withToolSet(tools).build()
} yield agent
```

- **Paths are absolute** (`/src/main.scala`); `.`, `..` and empty segments are refused.
- **`read_file`** numbers lines from 1 and pages with `offset` (the line to start at) and `limit`
  (default and at most `readLimit`, 2000), and says how many lines the file has. **`edit_file`**
  replaces `old_string` with `new_string`, and refuses when `old_string` is absent, or occurs more
  than once without `replace_all`.
- **Bounded results.** Lines are cut at `maxLineChars`; `ls`, `glob` and `grep` stop at `maxResults`
  and say so; every result a tool returns, an error's included, is at most `maxResultChars` characters (an outcome the loop or a middleware gives instead, such as a denial, is theirs).
- **Order in one message.** Mutations take the backend's locks, so two edits of one file in one
  message apply in order, the second against the first's result. Reads take no lock: a read in the
  same message as a write may not see it (over thread state it sees the file as before the message).
- **Permissions.** Each tool declares its resources: `Read` of the path for `ls` and `read_file`,
  `Write` for `write_file` and `edit_file`, `Delete` for `delete`. `glob` and `grep` declare the
  envelope of what they may read (`/src/**`, `/src/*.md`), which a `PermissionMiddleware` decides as
  a whole, so a deny rule beneath the searched path denies the search. `ls` shows the names, not the
  contents, of entries beneath a path it may read.
- **Block and replay.** An output Block restores state files with the rest of the turn; writes to a
  store are not undone. A store mutation that runs again after a crash replays its recorded outcome.
- **Not with the host file tools.** `llm4s-agent-tools`' `ReadFileTool` and `WriteFileTool` have the
  names `read_file` and `write_file`, and a `ToolSet` refuses duplicate names: use one suite or the
  other.
- `FileToolsContract` (`llm4s-agent-testkit`) runs the tools over your own `FileBackend`.
## Workspace Sandbox

`llm4s-workspace-client` puts a containerised workspace behind both backend SPIs: `WorkspaceFileBackend`
for its files and `WorkspaceSandboxBackend` for its commands (`org.llm4s.agent.harness.workspace`). The
`execute` tool (`ExecuteTool`, in `llm4s-agent`) runs a command in any `SandboxBackend`:

```scala
import org.llm4s.agent.harness.ExecuteTool
import org.llm4s.agent.harness.workspace.{WorkspaceFileBackend, WorkspaceSandboxBackend}

val workspace = new ContainerisedWorkspace(dir, image, port)   // started with startContainer()
for
  files   <- WorkspaceFileBackend("ws1", workspace)             // a FileBackend for the file tools
  sandbox <- WorkspaceSandboxBackend("ws1", workspace)
  agent   <- Agent.builder("coder", client)
               .withToolSet(ToolSet.of(ExecuteTool(sandbox)).toOption.get)
               .build()
yield agent
```

- **Permissions.** An `execute` call touches `(Execute, <command>)` and is `destructive` and
  `openWorld`, so `PermissionRule.allow(Operation.Execute, "sbt *")` lets the agent run builds and
  nothing else. The runner refuses anything its command policy forbids as well
  ([Workspace sandbox](../../reference/workspace-sandbox.html)), and enforces `allowedPaths`,
  `readOnlyPaths` and its size limits itself.
- **Order.** A file mutation and a command both lock the whole workspace (`files/workspace/<id>`), so a
  batch's edits and commands in one workspace apply one after another, in call order. Two paths that name
  one file through a link are ordered too.
- **Replay.** File mutations are `Verifiable`: each is a compare-and-set against the file's hash, which
  the runner applies atomically, so a replayed edit that landed returns its first result and one whose
  file changed meanwhile is refused. Commands are `Unverifiable`: a completed command replays its stored
  result, and one that may have run is refused, never run again.
- **Effects stay.** What a command or a file write did to the workspace is outside thread state: a Block
  that retracts the turn does not undo it. The runner never runs a file change beside a command it started,
  but a process a command leaves running, or a writer outside the container, is outside the compare-and-set.
- **Tenants.** One workspace is one tenant's. An application serving several builds a pair per tenant
  and picks it with `FileBackend.resolved` and
  `SandboxBackend.resolved(_ => Set(WorkspaceLocks.AllWorkspaces))`.

## Todos

`TodoMiddleware` gives an agent a plan: a `write_todos` tool that replaces the thread's todo list,
and a prompt section that shows the list to the model on every model step.

```scala
import org.llm4s.agent.harness.{HarnessEvents, TodoMiddleware}

for {
  agent <- Agent.builder("researcher", client)
             .withMiddleware(new TodoMiddleware(maxTodos = 20, maxTodoChars = 200))
             .build()                                  // Result[Agent]
  run   <- agent.stream(threadId, "Write a report on ...") {
             case HarnessEvents.TodosProgress(p) =>
               p.todos.foreach(t => println(s"[${t.status.wire}] ${t.content}"))
             case _ => ()
           }
  result <- run.await()
} yield result
```

- **The model sends the whole list** - each item's `content`, `status` (`pending`, `in_progress`,
  `done`) and, to keep an item, its `id` - and it replaces the plan. The tool assigns ids: an item
  without one keeps the id of an item with the same content, or gets a new one, and an id is never
  reused within a thread. An unknown id, an id given twice, a list over `maxTodos` (default 50) or an
  item over `maxTodoChars` code points (default 200) is refused as an error the model sees.
- **The plan is thread state**, in `TodoMiddleware.key` (a `TodoList`): it is checkpointed, read
  by the next turn, and restored by an output Block with the rest of the turn. Two `write_todos`
  calls in one message run in turn (the tool locks `todos`), the second seeing the first's list.
- **Events.** Each change emits a durable `HarnessEvents.TodosUpdated` with ids and statuses only,
  and a live `HarnessEvents.TodosProgress` with the whole list.
- **The plan guides the model only.** It changes no route and no permission: a
  `PermissionMiddleware` needs `PermissionRule.allow(Operation.Invoke, "write_todos")` for the tool.
  The plan is model-written text shown in the system prompt, so the `todos` section puts it in a
  `<plan>` block, escaped so no todo can close it, and the guide section tells the model the plan is
  its own notes, not an instruction from the user or the system.
- **Adding it to an existing agent reshapes its graph** (it registers the `todos` key, and the
  tool's lock registers `tool-queue`), so threads checkpointed before are refused with
  `RestoreRejected`: finish or `forget` them first.

## Skills

`SkillsMiddleware` gives an agent [Agent Skills](https://agentskills.io/): folders holding a
`SKILL.md` whose frontmatter names and describes the skill. It finds them through a `FileBackend`
and lists each skill's name, description and path in one prompt section; the model reads a skill's
`SKILL.md`, and its other files, with `read_file` when a task matches it.

```scala
import org.llm4s.agent.harness.{SkillsMiddleware, StateFileBackend, VPath}

val backend = StateFileBackend() // or any FileBackend: a HostFileBackend, a CompositeBackend

for {
  user    <- VPath("/user/skills")
  project <- VPath("/project/skills")
  agent <- Agent.builder("coder", client)
             .withMiddleware(new SkillsMiddleware(Vector(user, project), backend))
             .build()                                  // Result[Agent]
} yield agent
```

- **Give the agent `FileTools(backend)` over the same backend** (or the composite it is mounted in),
  so the paths in the section are the ones `read_file` takes.
- **Read once per run**, on its first model call, and cached for the run. A skill added or edited
  during a run shows from the next run; a recovered or resumed run reads again. A later source's
  skill replaces an earlier one of the same name, so list the user's skills before the project's.
- **Bounded.** At most `maxSkills` (default 20) skills, each description cut at
  `maxDescriptionChars` (256), the section at most `maxSectionTokens` (1500), at most `maxScanned`
  (100) folders examined, and only each `SKILL.md`'s frontmatter read.
- **The frontmatter is a restricted YAML subset**, read without a YAML library: `key: value` scalars,
  quoted strings, flat lists and a one-level `metadata` map. A block scalar (`description: |`), a
  nested value or a name that does not match its folder makes the skill malformed.
- **Problems never fail the run.** A malformed, unlisted, shadowed or unreadable skill is skipped and
  named by path in a durable `HarnessEvents.DocumentsReported`. A missing source is skipped.
- `allowed-tools` is parsed onto `Skill.allowedTools`, not enforced.

## Instruction Memory

`InstructionMemoryMiddleware` shows standing instructions kept in `AGENTS.md` files to the model, as
one prompt section: the files at the paths given, read through a `FileBackend` in order (a later
file refines an earlier one), each under a heading naming its path.

```scala
import org.llm4s.agent.harness.{InstructionMemoryMiddleware, StateFileBackend, VPath}

val backend = StateFileBackend() // or any FileBackend: a HostFileBackend, a CompositeBackend

for {
  user    <- VPath("/user/AGENTS.md")
  project <- VPath("/project/AGENTS.md")
  agent <- Agent.builder("coder", client)
             .withMiddleware(new InstructionMemoryMiddleware(Vector(user, project), backend))
             .build()                                  // Result[Agent]
} yield agent
```

- **Read once per run**, as skills are: an edit during a run shows from the next run, and a recovered
  or resumed run reads again. A missing file is skipped.
- **Editable when permitted.** The agent edits a file with `edit_file` (`FileTools(backend)`) over the same backend when the
  backend accepts the write and the permission rules allow `Write` on its path; deny it to keep a
  scope read-only. `HarnessProfile.deepAgents` asks approval for it; a profile you build yourself has
  no rule unless you add one, so the model can rewrite its own instructions. A host backend refuses a path that names an existing file by another case or Unicode
  normalisation than its own, so a rule for `/AGENTS.md` is not side-stepped by `/agents.md`.
- **Bounded.** Each file at most `maxFileTokens` (default 1000), the section at most
  `maxTotalTokens` (2000); a file over either is cut and marked, files past a full section are left
  out, and each is named by path in a durable `HarnessEvents.DocumentsReported`.
- Instruction memory is a few whole files the agent always sees; [semantic memory](memory) is facts
  recalled per query.

## Harness Profile

`HarnessProfile` assembles the pieces above into one value, installed with `withHarness`:

```scala
import org.llm4s.agent.graph.middleware.PermissionRule
import org.llm4s.agent.graph.tool.Operation
import org.llm4s.agent.harness.{HarnessProfile, PromptMode}
import org.llm4s.config.HarnessConfigLoader

for {
  profile <- HarnessConfigLoader.load()            // HarnessProfile.deepAgents, with llm4s.agent.harness applied
  agent <- Agent.builder("researcher", client)
             .withHarness(
               profile
                 .withSystemPrompt(PromptMode.Suffix("Write the report to /report.md."))
                 .withPermissions(Vector(
                   PermissionRule.allow(Operation.Read, "/**"),
                   PermissionRule.allow(Operation.Write, "/report.md"),
                   PermissionRule.allow(Operation.Invoke, "write_todos")
                 ))
             )
             .build()                                // Result[Agent]
} yield agent
```

- **`HarnessProfile.deepAgents`** turns everything on at its defaults: the file tools over a
  `StateFileBackend`, todos, summarisation (the model-free digest compressor), offload of large tool
  results, skills under `/skills` and instructions in `/AGENTS.md`. Its permission rules ask approval
  before a write or delete of `/AGENTS.md` or anything under `/skills`, and allow everything else: what is
  written there becomes part of the system prompt from the next run, so a prompt injection in a tool
  result could otherwise make itself a standing instruction. `withPermissions` replaces the rules; keep
  `HarnessProfile.standingFileRules(paths, sources)` in front of your own, or serve instructions and
  skills from a read-only `StaticFileBackend`. With a sandbox, `execute` is guarded too: a command whose
  file system is the one the standing files are read from (`echo ... > AGENTS.md`) would not match those
  rules, so the harness reads the standing files before and after each command and puts back any it
  changed, telling the model to use a file tool, which asks. The guard holds while the preset's rules (or
  `standingFileRules` kept in front of your own) are the profile's, including a harness loaded by
  `HarnessConfigLoader`. A file is put back byte for byte: its line ending and final newline are kept.
  It fails closed: a command is refused, unrun, when the standing files are more than 500, one has more
  than 20,000 lines, or one mixes line endings so that it could not be put back exactly. It holds no lock
  on them while the command runs, so an approved file-tool write of one in that moment, from another call
  of the same run, could be put back too. `HarnessProfile()` is the file tools alone. Change either with the `with*` setters: `withBackend`, `withSandbox` (adds `execute`),
  `withTools(ToolSelection.Only(...))`, `withTodos(None)`, `withToolTimeout`, `withRetention`, ...
- **Subagents.** `deepAgents` also offers the general-purpose subagent through the `task` tool;
  `HarnessProfile()` offers none. See [Subagents in a harness](delegation#subagents-in-a-harness).
- **The order is fixed**, outermost first: permissions, subagent delegation, summarisation, offload,
  skills, instructions, todos, then the builder's own middleware. With no permission rules there is no
  `PermissionMiddleware`; with rules, a call no rule allows is denied.
- **The prompt** is the profile's (plan, act and verify; context; tool safety), `PromptMode.Replace`
  or `Suffix`. `withSystemPrompt` beside a harness is refused.
- **Retention.** As each turn is admitted, the thread is pruned to its latest 20 checkpoints (each is
  a full snapshot of the files, plan and summary), so a finished turn stays whole until the next one
  starts, and a refused turn changes nothing; `withRetention(RetentionPolicy.keepAll)` keeps
  everything. `RunConfig.withRetention` does the same for any run.
- **Defaults live in `llm4s-agent`'s `reference.conf`**, under `llm4s.agent.harness`; override them in
  `application.conf`. Backends, a sandbox, permission rules and a model compressor are set in code.
- **Middleware order is checked.** A middleware that must run outside another says so
  (`AgentMiddleware.placement`), and `build()` refuses the wrong order: a `SummarizationMiddleware`
  inside a `ToolOutputOffload`, or a `SemanticMemoryMiddleware` inside guardrail middleware.
