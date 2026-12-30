---
layout: page
title: A Scala Coding Agent
description: "Build a coding agent in Scala that compiles a project, proposes edits you approve and runs the tests in a sandbox, with a recorded run on a local model."
search_title: "Build a coding agent in Scala with a sandbox and approvals"
nav_order: 19
parent: Agents
grand_parent: User Guide
type: guide
since: 1.2.0
---

# A Scala coding agent
{: .no_toc }

An agent that reads a Scala project, compiles it, proposes edits, and runs the tests until they pass. You approve every
edit before it is applied.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Try it without a model

You need only sbt: the model is scripted, so there is no API key, no Docker and no Scala CLI to install.

```bash
sbt "workspaceSamples/runMain org.llm4s.samples.workspace.ScalaFixerOfflineExample"
```

The project has a compile error and, behind it, a failing test. The agent asks about each edit; answer `y` to apply it.
Any other answer rejects it, and the model is told why.

```text
The agent wants to change /src/Cart.scala:
  - item.price * item.quantity
  + item.priceInCents * item.quantity
Apply it? [y/N]
```

The compiler and the tests are real. They run in the example's own JVM, which is not a sandbox, so use this version only
with the scripted model.

## What the agent may do

The agent is an ordinary `Agent` with the [harness](harness) over a [workspace](../../reference/workspace-sandbox): the
workspace holds the files and runs the commands. Four rules decide what it may do, and what no rule matches is denied.

```scala
import org.llm4s.agent.Agent
import org.llm4s.agent.graph.middleware.PermissionRule
import org.llm4s.agent.graph.tool.Operation
import org.llm4s.agent.harness.HarnessProfile
import org.llm4s.agent.harness.workspace.{ WorkspaceFileBackend, WorkspaceSandboxBackend }
import org.llm4s.llmconnect.LLMClient
import org.llm4s.shared.WorkspaceAgentInterface
import org.llm4s.types.Result

val rules = Vector(
  PermissionRule.allow(Operation.Read, "/**"),
  PermissionRule.ask(Operation.Write, "/src/**"),
  PermissionRule.allow(Operation.Execute, "scala-cli compile --server=false ."),
  PermissionRule.allow(Operation.Execute, "scala-cli test --server=false .")
)

def codingAgent(client: LLMClient, workspace: WorkspaceAgentInterface): Result[Agent] =
  for {
    files   <- WorkspaceFileBackend("scala-project", workspace)
    sandbox <- WorkspaceSandboxBackend("scala-project", workspace)
    agent <- Agent
      .builder("scala-fixer", client)
      .withHarness(HarnessProfile().withBackend(files).withSandbox(sandbox).withPermissions(rules))
      .withMaxSteps(30)
      .build()
  } yield agent
```

| The agent wants to | What happens |
|---|---|
| Read, list or search the project's files | Allowed |
| Edit a file under `/src` | The run waits for your answer |
| Edit a test or `project.scala` | Denied, so it cannot make a test pass by changing it |
| Delete a file | Denied |
| Reach a file outside the project | Refused: `/` is the project, and a path with `..` is not valid |
| Compile or test, with exactly these commands | Allowed |
| Run any other command | Denied |

The sample's own agent, [`ScalaFixer`](https://github.com/llm4s/llm4s/blob/main/modules/workspace/workspaceSamples/src/main/scala/org/llm4s/samples/workspace/ScalaFixer.scala),
adds instructions for the model and the loop that asks you: an edit that needs approval suspends the run, and your
answer resumes it ([Human Review](human-review)).

The model's text could contain control characters that make a terminal erase a line you should see, so the sample shows
them as text: an escape character appears as `\^[`.

When you review an edit, look for a `//> using` line. Scala CLI reads those in any source file, so an edit under `/src`
can add a dependency.

## Run it on a real model

This needs Docker and a [configured provider](../../getting-started/configuration). Commands in the container have no
network, so the image must already hold Scala CLI, the compiler and MUnit.

1. Build the workspace-runner image, then the image that adds Scala CLI to it. `docker images llm4s/workspace-runner`
   shows the tag to use for `TAG`:

   ```bash
   sbt workspaceRunner/Docker/publishLocal
   docker build --build-arg RUNNER=llm4s/workspace-runner:TAG -t llm4s/workspace-scala-cli modules/workspace/workspaceSamples/src/main/docker/scala-cli
   ```

   Scala CLI's image is published for amd64 only. On an Apple silicon Mac, run
   `export DOCKER_DEFAULT_PLATFORM=linux/amd64` before these two builds and in the terminal that runs the agent, so that
   Docker builds and runs everything for amd64. This has not been tried on such a Mac.

2. Choose the model. The samples use a local [Ollama](../../getting-started/ollama-quickstart) by default. The model must
   support tools, and it needs room for the project's files and the compiler's output, so give it a larger context:

   ```bash
   OLLAMA_CONTEXT_LENGTH=12288 ollama serve
   ollama run qwen3:8b "hi"    # in another terminal: loads the model, so the first request does not time out
   export OLLAMA_MODEL=qwen3:8b
   ```

3. Run the agent:

   ```bash
   sbt "workspaceSamples/runMain org.llm4s.samples.workspace.ScalaFixerExample llm4s/workspace-scala-cli"
   ```

## A recorded run

Recorded on 31 December 2026 with `qwen3:8b` on Ollama, on a laptop GPU with 6 GB of memory. It took about six minutes,
including the time to review the two edits. Terminal colours, log lines, Scala CLI's hints and
repeated compiles are left out, and each approval is shown where it was asked. The runner was a test build that keeps its connection open; see
[Limits](#limits).

The agent compiles the project and reads the error:

```text
> execute {"workdir":"/","command":"scala-cli compile --server=false ."}
exit code: 1
stderr:
-- [E008] Not Found Error: /workspace/src/Cart.scala:5:27 ----------------------
5 |    items.map(item => item.price * item.quantity).sum
  |                      ^^^^^^^^^^
  |                      value price is not a member of Item
1 error found
Compilation failed
```

The compiler names the file as the container does, so the model's first guess at its path fails. It lists the
directories and finds the file:

```text
> read_file {"path":"/workspace/src/Cart.scala"}
{"error":"read /workspace/src/Cart.scala: not found"}

> ls {"path":"/"}
/project.scala (69 bytes)
/src/
/test/

> ls {"path":"/src"}
/src/Cart.scala (261 bytes)

> read_file {"path":"/src/Cart.scala"}
     1	final case class Item(name: String, priceInCents: Int, quantity: Int)
     2	
     3	object Cart:
     4	  def total(items: List[Item]): Int =
     5	    items.map(item => item.price * item.quantity).sum
     6	
     7	  def discounted(totalInCents: Int, percent: Int): Int =
     8	    totalInCents - percent
```

It proposes the first edit, which was approved:

```text
The agent wants to change /src/Cart.scala:
  - item.price
  + item.priceInCents
Apply it? [y/N] y
```

The project compiles, and the tests show the second bug:

```text
> execute {"workdir":"/","command":"scala-cli test --server=false ."}
exit code: 1
stdout:
CartSuite:
  + total multiplies each price by its quantity 0.01s
==> X CartSuite.discounted takes a percentage off  0.033s munit.ComparisonFailException: /workspace/test/Cart.test.scala:6
5:  test("discounted takes a percentage off"):
6:    assertEquals(Cart.discounted(2000, 10), 1800)
values are not the same
=> Obtained
1990
=> Diff (- obtained, + expected)
-1990
+1800
```

It proposes the second edit, also approved, and runs the tests again:

```text
The agent wants to change /src/Cart.scala:
  - totalInCents - percent
  + totalInCents - (totalInCents * percent / 100)
Apply it? [y/N] y

> execute {"command":"scala-cli test --server=false .","workdir":"/"}
exit code: 0
stdout:
CartSuite:
  + total multiplies each price by its quantity 0.009s
  + discounted takes a percentage off 0.001s
```

## Limits

- **A long run in the container can stop part-way.** The workspace runner does not answer the client's WebSocket pings,
  so the client reconnects every two minutes, and a command running at that moment fails the run with
  `CONNECTION_CLOSED`. Two of the three runs
  made for this page with the usual runner stopped that way. The edits you approved stay in the project.
- **A small model can give up.** In the first run for this page, `qwen3:8b` ran the compiler in `/src`, where Scala CLI
  does not see `project.scala`, and stopped. The sample's instructions now tell it to run commands in `/`.
- **A new dependency cannot be downloaded** in the container. Add it to the image, as the
  [Dockerfile](https://github.com/llm4s/llm4s/blob/main/modules/workspace/workspaceSamples/src/main/docker/scala-cli/Dockerfile)
  does for MUnit.

## Next steps

- [The Agent Harness](harness): file backends, plans, skills and instructions
- [Human Review](human-review): approvals that survive a restart
- [Workspace Sandbox](../../reference/workspace-sandbox): what a command in the container may do
