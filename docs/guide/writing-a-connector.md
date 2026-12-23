---
layout: page
title: Writing a Connector
description: "Connect a wiki, repository or document system to LLM4S RAG: list changes and deletions from a saved cursor, read documents by id, and report who may read them."
search_title: "Write an incremental document connector for LLM4S RAG"
parent: Contribute
nav_order: 10
type: guide
module: [llm4s-rag-loader-api, llm4s-rag-loader-testkit]
since: 1.2.0
---

# Writing a Connector
{: .no_toc }

List what changed in a source from a saved cursor, read one document at a time, and say who may read it.
{: .fs-6 .fw-300 }

## Table of contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## When to use a connector

A [`DocumentLoader`](document-loaders) lists its whole source on every sync and hands over documents with their
content. That is enough for most sources, and `RAG.sync` takes one directly.

A `SourceConnector` is for an application that syncs a large source often, or queues the work: it lists changes a page
at a time, without content, and reads each document later, by id. `RAG.sync` does not take a connector; the application
runs the loop below and stores the documents. The contract is Experimental until two different connectors use it.

A connector depends on `llm4s-rag-loader-api`, which brings `llm4s-core` and nothing of `llm4s-rag`:

```scala
libraryDependencies ++= Seq(
  "org.llm4s" %% "llm4s-rag-loader-api"     % llm4sVersion,
  "org.llm4s" %% "llm4s-rag-loader-testkit" % llm4sVersion % Test
)
```

## Syncing a source

A sync is a round of pages. Save a page's cursor only once everything in the page is stored: after a crash the same
page comes again, and storing it twice must do no harm.

```scala
import org.llm4s.rag.loader.*
import org.llm4s.types.Result

trait Storage {
  def cursor: Result[Option[SyncCursor]]
  def store(change: DocumentChange): Result[Unit]     // upsert or delete, and mark a present one as listed
  def save(cursor: Option[SyncCursor]): Result[Unit]
  def startRound(): Result[Unit]                      // forget which documents were listed
  def removeUnlisted(): Result[Unit]
}

def nextPage(connector: SourceConnector, storage: Storage): Result[Boolean] =
  for {
    cursor <- storage.cursor
    answer <- connector.changes(cursor)
    more <- answer match {
      case ChangesResult.CursorExpired =>
        for {
          _ <- storage.save(None)
          _ <- storage.startRound()
        } yield true
      case ChangesResult.Page(page) =>
        for {
          _ <- page.changes.foldLeft[Result[Unit]](Right(()))((done, change) => done.flatMap(_ => storage.store(change)))
          _ <- if (page.completesFullListing) storage.removeUnlisted() else Right(())
          _ <- storage.save(Some(page.cursor))
          _ <- if (page.hasMore) Right(()) else storage.startRound()
        } yield page.hasMore
    }
  } yield more
```

- **Remove unlisted documents only when `completesFullListing` is true**, and only those no page of the round listed. Keep
  the marks where they survive a restart.
- **Save the cursor before you forget the marks.** The other way round, a crash in between repeats the last page with
  only its own documents marked, and removes all the others. Old marks that stay only delay a removal by a round.
- **Ask for a full round now and then**, by passing no cursor: many sources do not report deletions.
- **A `Left` says nothing about the documents.** Keep what you have and ask again with the same cursor.
- `DocumentRef.toVersion` tells whether a listed document is one you already hold.

`read(id)` answers `Found`, `Gone` or `NoAccess`. A `Left` is a failure to retry, never a reason to delete.

## Who may read a document

Each listed document carries its `Readers`, by the source's own names, which the application turns into its principals:

| `Readers` | Meaning | `Visibility` to store |
|---|---|---|
| `Unrestricted` | the source does not restrict it, or has no permissions for single documents | `Public` |
| `Restricted(users, groups)` | any of these users, or members of these groups | `restricted`, with the principals you know |
| `Nobody` | no one | `Nobody` |
| `Unknown` | the source could not say | `Nobody`, until it is known |

A name you do not know admits no one; if you know none of them, store `Nobody`. A connector whose source needs
membership of two groups at once resolves that to users, or answers `Unknown`: it never reports more readers than the
source admits. A change to the readers alone is a change, listed with the version the document already has.

## Implementing one

- **Keep no state between calls.** Everything needed to go on is in the cursor. Put what the cursor depends on, such
  as the address or a filter, in it too, and answer `CursorExpired` when it differs.
- **Never leave out what you could not list.** Answer a `Left`: a full round that skipped a document has it removed.
- **Take the position for the next round when a round starts**, not when it ends, or changes made meanwhile are lost.
- **Go back by an overlap** when the source's change times are not exact, as a setting of your connector. Apply it when
  a round starts, not on every page, or the round never ends.
- **Read permission failures narrowly.** `NoAccess` is about one document; an expired credential is a `Left`.

`S3DocumentSource` is a connector: each of its rounds is a full listing, page by page, and it reports every document
`Unrestricted`, as it does not read object ACLs or bucket policies.

```scala
import org.llm4s.rag.loader.SourceConnector
import org.llm4s.rag.loader.s3.S3DocumentSource

val connector: SourceConnector = S3DocumentSource("my-bucket", prefix = "docs/")
```

## Testing one

`SourceConnectorContract` runs your connector as an application would, stops after every page, before and after the
cursor was saved, goes on with a new connector, and compares the result with the source. Give it a fixture that can
change the source:

```scala
import org.llm4s.rag.loader.testkit.{ ConnectorFixture, SourceConnectorContract }
import org.scalatest.funsuite.AnyFunSuite

class GitConnectorContractSpec extends AnyFunSuite with SourceConnectorContract {
  protected def newFixture(): ConnectorFixture = new GitFixture() // put, delete and connect, over a temporary repository
}
```

Make the fixture's pages hold at most three documents. Set `reportsDeletions` to false if an incremental round does not
report deletions, and override `setReaders` if the source has readers.

## See also

- [Document Loaders](document-loaders) - the loaders `RAG.sync` takes
- [Permission-Based RAG](permission-based-rag) - collections, principals and `Visibility`
