package org.llm4s.agent.a2a

import org.llm4s.agent.graph.{ Principal, RunConfig, TenantId }
import org.llm4s.annotation.Experimental

/**
 * Who a request acts for. The transport decides it from the request's authentication; the adapter never reads a
 * tenant from the A2A payload. A task is visible only in the scope that created it: in another, `GetTask` and
 * `CancelTask` answer `TaskNotFoundError`, and a context (an llm4s thread) of another tenant is refused by the agent.
 * There is no default, so a server names one.
 */
@Experimental
enum A2aScope:

  /** Requests of one tenant, acting as `principal`: each run carries both in its `RunConfig`. */
  case Tenant(tenantId: TenantId, principal: Principal)

  /** No tenancy: a single-tenant server, or one that isolates tenants by other means. */
  case Unscoped

  private[a2a] def tenant: Option[TenantId] = this match
    case Tenant(t, _) => Some(t)
    case Unscoped     => None

  /** A fresh `RunConfig` (a new run id) for one run in this scope. */
  private[a2a] def runConfig: RunConfig = this match
    case Tenant(t, p) => RunConfig().withTenantId(t).withPrincipal(p)
    case Unscoped     => RunConfig()
