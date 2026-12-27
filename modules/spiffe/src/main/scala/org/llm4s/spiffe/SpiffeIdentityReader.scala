package org.llm4s.spiffe

import org.llm4s.annotation.Experimental
import org.llm4s.llmconnect.auth.{ IdentityTokenProvider, SocketIdentityReader }

/** Found with `ServiceLoader` for `IdentitySource.Socket`; every fetch asks the agent for a new JWT-SVID. */
@Experimental
final class SpiffeIdentityReader extends SocketIdentityReader:

  override def provider(socket: Option[String], audience: String, spiffeId: Option[String]): IdentityTokenProvider =
    () => SpiffeWorkloadApi.fetch(socket, audience, spiffeId, SpiffeWorkloadApi.DefaultTimeout)
