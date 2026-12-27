package org.llm4s.agent.a2a

import org.llm4s.agent.{ AgentFixture, CompletionFixture, ScriptedLLMClient }
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The card's security schemes and requirements, as `a2a.proto` 1.0 writes them in JSON. */
class A2aSecuritySpec extends AnyFlatSpec with Matchers:

  import A2aSecurityScheme.*
  import A2aTestSupport.card

  private val orders   = Map("orders:read" -> "Read orders", "orders:write" -> "Change orders")
  private val authUrl  = "https://auth.example.com/authorize"
  private val tokenUrl = "https://auth.example.com/token"

  private def written(scheme: A2aSecurityScheme): ujson.Value =
    card.withSecuritySchemes(Map("s" -> scheme)).toJson("securitySchemes")("s")

  private def problems(card: A2aAgentCard): String =
    card.validated.fold(_.message, _ => fail("expected a refusal"))

  private def problemsOf(scheme: A2aSecurityScheme): String =
    problems(card.withSecuritySchemes(Map("s" -> scheme)))

  "A card's security schemes" should "write an API key with its location" in {
    written(ApiKey(A2aApiKeyLocation.Header, "X-API-Key")) shouldBe
      ujson.Obj("apiKeySecurityScheme" -> ujson.Obj("location" -> "header", "name" -> "X-API-Key"))
    written(ApiKey(A2aApiKeyLocation.Query, "key", Some("Ask us for one"))) shouldBe ujson.Obj(
      "apiKeySecurityScheme" -> ujson.Obj("description" -> "Ask us for one", "location" -> "query", "name" -> "key")
    )
    written(ApiKey(A2aApiKeyLocation.Cookie, "sid"))("apiKeySecurityScheme")("location").str shouldBe "cookie"
  }

  it should "write HTTP authentication, OpenID Connect and mutual TLS" in {
    written(HttpAuth("Bearer")) shouldBe ujson.Obj("httpAuthSecurityScheme" -> ujson.Obj("scheme" -> "Bearer"))
    written(HttpAuth("Bearer", Some("JWT"), Some("From the portal"))) shouldBe ujson.Obj(
      "httpAuthSecurityScheme" ->
        ujson.Obj("description" -> "From the portal", "scheme" -> "Bearer", "bearerFormat" -> "JWT")
    )
    val discovery = "https://auth.example.com/.well-known/openid-configuration"
    written(OpenIdConnect(discovery, Some("Sign in"))) shouldBe ujson.Obj(
      "openIdConnectSecurityScheme" -> ujson.Obj("description" -> "Sign in", "openIdConnectUrl" -> discovery)
    )
    written(MutualTls()) shouldBe ujson.Obj("mtlsSecurityScheme" -> ujson.Obj())
    written(MutualTls(Some("Our CA"))) shouldBe
      ujson.Obj("mtlsSecurityScheme" -> ujson.Obj("description" -> "Our CA"))
  }

  it should "write each OAuth 2.0 flow" in {
    val metadata = "https://auth.example.com/.well-known/oauth-authorization-server"
    val refresh  = "https://auth.example.com/refresh"
    val scopes   = ujson.Obj("orders:read" -> "Read orders", "orders:write" -> "Change orders")

    written(
      OAuth2(
        A2aOAuthFlow.AuthorizationCode(authUrl, tokenUrl, orders, pkceRequired = true, refreshUrl = Some(refresh)),
        metadataUrl = Some(metadata),
        description = Some("Our accounts")
      )
    ) shouldBe ujson.Obj(
      "oauth2SecurityScheme" -> ujson.Obj(
        "description" -> "Our accounts",
        "flows" -> ujson.Obj(
          "authorizationCode" -> ujson.Obj(
            "authorizationUrl" -> authUrl,
            "tokenUrl"         -> tokenUrl,
            "refreshUrl"       -> refresh,
            "scopes"           -> scopes,
            "pkceRequired"     -> true
          )
        ),
        "oauth2MetadataUrl" -> metadata
      )
    )
    written(OAuth2(A2aOAuthFlow.AuthorizationCode(authUrl, tokenUrl, orders))) shouldBe ujson.Obj(
      "oauth2SecurityScheme" -> ujson.Obj(
        "flows" -> ujson.Obj(
          "authorizationCode" ->
            ujson.Obj("authorizationUrl" -> authUrl, "tokenUrl" -> tokenUrl, "scopes" -> scopes)
        )
      )
    )
    // `scopes` is a required field, so it is written when there are none
    written(OAuth2(A2aOAuthFlow.ClientCredentials(tokenUrl))) shouldBe ujson.Obj(
      "oauth2SecurityScheme" -> ujson.Obj(
        "flows" -> ujson.Obj("clientCredentials" -> ujson.Obj("tokenUrl" -> tokenUrl, "scopes" -> ujson.Obj()))
      )
    )
    val device = "https://auth.example.com/device"
    written(OAuth2(A2aOAuthFlow.DeviceCode(device, tokenUrl, orders, Some(refresh)))) shouldBe ujson.Obj(
      "oauth2SecurityScheme" -> ujson.Obj(
        "flows" -> ujson.Obj(
          "deviceCode" -> ujson.Obj(
            "deviceAuthorizationUrl" -> device,
            "tokenUrl"               -> tokenUrl,
            "refreshUrl"             -> refresh,
            "scopes"                 -> scopes
          )
        )
      )
    )
  }

  "A card's security requirements" should "write the alternatives in order, each with its schemes and scopes" in {
    val json = card
      .withSecuritySchemes(
        Map(
          "oauth" -> OAuth2(A2aOAuthFlow.ClientCredentials(tokenUrl, orders)),
          "mtls"  -> MutualTls(),
          "key"   -> ApiKey(A2aApiKeyLocation.Header, "X-API-Key")
        )
      )
      .withSecurityRequirements(
        Vector(A2aSecurityRequirement("oauth", Vector("orders:read")).and("mtls"), A2aSecurityRequirement("key"))
      )
      .toJson

    json("securityRequirements") shouldBe ujson.Arr(
      ujson.Obj(
        "schemes" -> ujson.Obj(
          "mtls"  -> ujson.Obj("list" -> ujson.Arr()),
          "oauth" -> ujson.Obj("list" -> ujson.Arr("orders:read"))
        )
      ),
      ujson.Obj("schemes" -> ujson.Obj("key" -> ujson.Obj("list" -> ujson.Arr())))
    )
    json("securitySchemes").obj.keys.toVector shouldBe Vector("key", "mtls", "oauth")
  }

  it should "join the scopes of a scheme named twice in one alternative" in {
    A2aSecurityRequirement("oauth", Vector("a", "b")).and("oauth", Vector("b", "c")).schemes shouldBe
      Map("oauth" -> Vector("a", "b", "c"))
  }

  "A card" should "leave both fields out when it was given neither" in {
    card.toJson.obj.keySet should contain noneOf ("securitySchemes", "securityRequirements")
  }

  it should "be valid with every kind of scheme" in {
    val secured = card
      .withSecuritySchemes(
        Map(
          "key"    -> ApiKey(A2aApiKeyLocation.Cookie, "sid"),
          "bearer" -> HttpAuth("Bearer"),
          "code"   -> OAuth2(A2aOAuthFlow.AuthorizationCode(authUrl, tokenUrl, orders)),
          "device" -> OAuth2(A2aOAuthFlow.DeviceCode("http://localhost:8180/device", "http://localhost:8180/token")),
          "oidc"   -> OpenIdConnect("https://auth.example.com/.well-known/openid-configuration"),
          "mtls"   -> MutualTls()
        )
      )
      .withSecurityRequirements(
        // OpenID Connect names its scopes in the discovery document, so the card cannot check them
        Vector(A2aSecurityRequirement("oidc", Vector("email")), A2aSecurityRequirement("code", Vector("orders:write")))
      )
    secured.validated shouldBe Right(secured)
  }

  it should "be refused when a scheme lacks what a client needs" in {
    problemsOf(ApiKey(A2aApiKeyLocation.Header, " ")) should include("securitySchemes.s.name is blank")
    problemsOf(HttpAuth("")) should include("securitySchemes.s.scheme is blank")
    problemsOf(OpenIdConnect("auth")) should
      include("securitySchemes.s.openIdConnectUrl 'auth' is not an absolute http or https URL")
    problems(card.withSecuritySchemes(Map(" " -> MutualTls()))) should include("a security scheme has a blank name")

    val code = problemsOf(
      OAuth2(A2aOAuthFlow.AuthorizationCode("a", "b", refreshUrl = Some("c")), metadataUrl = Some("d"))
    )
    Seq("authorizationUrl 'a'", "tokenUrl 'b'", "refreshUrl 'c'", "oauth2MetadataUrl 'd'")
      .foreach(p => code should include(s"securitySchemes.s.$p is not"))
    val client = problemsOf(OAuth2(A2aOAuthFlow.ClientCredentials("a", refreshUrl = Some("b"))))
    Seq("tokenUrl 'a'", "refreshUrl 'b'").foreach(p => client should include(s"securitySchemes.s.$p is not"))
    val device = problemsOf(OAuth2(A2aOAuthFlow.DeviceCode("a", "b", refreshUrl = Some("c"))))
    Seq("deviceAuthorizationUrl 'a'", "tokenUrl 'b'", "refreshUrl 'c'")
      .foreach(p => device should include(s"securitySchemes.s.$p is not"))
  }

  it should "be refused when it requires a scheme it does not declare, or an OAuth scope the flow does not list" in {
    val secured = card.withSecuritySchemes(Map("oauth" -> OAuth2(A2aOAuthFlow.ClientCredentials(tokenUrl, orders))))
    problems(secured.withSecurityRequirements(Vector(A2aSecurityRequirement("oauth").and("bearer")))) should
      include("a security requirement names scheme 'bearer', which securitySchemes does not have")
    problems(
      secured.withSecurityRequirements(Vector(A2aSecurityRequirement("oauth", Vector("orders:read", "admin"))))
    ) should include("a security requirement asks scheme 'oauth' for scope 'admin', which its flow does not list")
  }

  "A2aServer" should "refuse a card whose security requirement names no declared scheme" in {
    val agent = AgentFixture.plain(ScriptedLLMClient.of(CompletionFixture.simple("hi")))
    A2aServer(agent, card.withSecurityRequirements(Vector(A2aSecurityRequirement("bearer")))).isLeft shouldBe true
  }
