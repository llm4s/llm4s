package org.llm4s.llmconnect.auth

/** Found with `ServiceLoader`; implemented by `llm4s-spiffe`, so core has no gRPC or SPIFFE dependency. */
private[llm4s] trait SocketIdentityReader:
  def provider(socket: Option[String], audience: String, spiffeId: Option[String]): IdentityTokenProvider
