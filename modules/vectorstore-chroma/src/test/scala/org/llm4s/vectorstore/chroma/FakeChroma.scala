package org.llm4s.vectorstore.chroma

import org.llm4s.http.{ HttpBody, HttpRequest, HttpResponse, Llm4sHttpClient, StreamingHttpResponse }
import org.llm4s.types.Result

import scala.collection.mutable

/** One HTTP request the store sent. */
final case class SentRequest(method: String, url: String, headers: Map[String, String], body: String) {
  def json: ujson.Value = ujson.read(body)
}

/**
 * A fake Chroma server: answers each request from `respond`, by method and URL, and records it. Any request `respond`
 * does not handle receives 599 so unexpected calls fail immediately.
 */
final class FakeChroma(respond: PartialFunction[(String, String), Result[HttpResponse]]) extends Llm4sHttpClient {

  val requests: mutable.Buffer[SentRequest] = mutable.ArrayBuffer.empty
  @volatile var closed: Boolean             = false

  private def handle(method: String, url: String, headers: Map[String, String], body: String): Result[HttpResponse] = {
    requests += SentRequest(method, url, headers, body)
    respond.applyOrElse((method, url), (_: (String, String)) => Right(HttpResponse(599, s"unexpected $method $url")))
  }

  def sent(method: String, url: String): Seq[SentRequest] =
    requests.filter(r => r.method == method && r.url == url).toSeq

  override def send(request: HttpRequest): Result[StreamingHttpResponse] = {
    val body = request.body match {
      case HttpBody.Text(text) => text
      case _                   => ""
    }
    handle(request.method.name, request.url, request.headers, body).map(_.toStreaming)
  }

  override def close(): Unit = closed = true
}

object FakeChroma {

  def ok(body: String): Result[HttpResponse] = Right(HttpResponse(200, body))

  def ok(body: ujson.Value): Result[HttpResponse] = ok(ujson.write(body))

  def status(code: Int, body: String = "{}"): Result[HttpResponse] = Right(HttpResponse(code, body))

  def collectionJson(
    id: String = "col-uuid-1",
    name: String = "vectors",
    dimension: Option[Int] = None,
    space: Option[String] = None,
    metadataSpace: Option[String] = None
  ): ujson.Obj = {
    val obj = ujson.Obj("id" -> id, "name" -> name)
    dimension.foreach(d => obj("dimension") = d)
    space.foreach(s => obj("configuration_json") = ujson.Obj("hnsw" -> ujson.Obj("space" -> s)))
    metadataSpace.foreach(s => obj("metadata") = ujson.Obj("hnsw:space" -> s))
    obj
  }

  val CollectionNotFound: Result[HttpResponse] =
    status(404, """{"error":"NotFoundError","message":"Collection [vectors] does not exist"}""")
}
