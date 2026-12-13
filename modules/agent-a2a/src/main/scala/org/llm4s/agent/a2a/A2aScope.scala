package org.llm4s.agent.a2a

import org.llm4s.agent.graph.{ Principal, RunConfig, TenantId, ThreadId }
import org.llm4s.annotation.Experimental

import java.security.MessageDigest

/**
 * Who a request acts for. The transport decides it from the request's authentication; the adapter never reads a
 * tenant or a principal from the A2A payload. A task and a context belong to the scope that created them, tenant and
 * principal both: in any other scope `GetTask`, `CancelTask` and a message on the task answer `TaskNotFoundError`, and
 * the same `contextId` names another thread ([[threadId]]). There is no default, so a server names one.
 */
@Experimental
enum A2aScope:

  /** Requests of one tenant, acting as `principal`: each run carries both in its `RunConfig`. */
  case Tenant(tenantId: TenantId, principal: Principal)

  /**
   * No tenancy: a single-tenant server, or one that isolates callers by other means. Every `Unscoped` request is the
   * same caller to the adapter, so each can read and answer the others' tasks and continue their contexts.
   */
  case Unscoped

  /**
   * The thread the context `contextId` of this scope runs on: `a2a/<contextId>` when [[Unscoped]], and
   * `a2a/<digest>/<contextId>` for a [[Tenant]], the digest being the first 16 hex characters of the SHA-256 of the
   * tenant id's length, a colon, the tenant id and the principal, each UTF-16 code unit as two bytes (so no two
   * tenant and principal pairs are hashed alike, malformed strings included). A client chooses its context ids, so the thread is never the bare id: one
   * caller's context cannot name another caller's thread, or a thread the application created outside A2A.
   */
  def threadId(contextId: String): ThreadId = this match
    case Unscoped => ThreadId(s"a2a/$contextId")
    case Tenant(t, p) =>
      val named = s"${t.value.length}:${t.value}${p.value}".toCharArray.flatMap(c => Array((c >> 8).toByte, c.toByte))
      val hash  = MessageDigest.getInstance("SHA-256").digest(named)
      ThreadId(s"a2a/${hash.take(8).map(b => f"$b%02x").mkString}/$contextId")

  /** A fresh `RunConfig` (a new run id) for one run in this scope. */
  private[a2a] def runConfig: RunConfig = this match
    case Tenant(t, p) => RunConfig().withTenantId(t).withPrincipal(p)
    case Unscoped     => RunConfig()
