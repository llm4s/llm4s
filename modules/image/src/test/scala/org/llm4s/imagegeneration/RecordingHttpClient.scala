package org.llm4s.imagegeneration

import org.llm4s.http.{ HttpRawResponse, HttpResponse, MultipartPart }
import org.llm4s.imagegeneration.provider.HttpClient

import scala.collection.mutable
import scala.concurrent.duration.FiniteDuration
import scala.util.{ Success, Try }

/** An [[HttpClient]] that records each call and answers every one with the same response. */
final class RecordingHttpClient(
  response: HttpResponse = HttpResponse(200, "{}"),
  raw: HttpRawResponse = HttpRawResponse(200, Array.emptyByteArray)
) extends HttpClient {

  final case class Call(method: String, url: String, headers: Map[String, String], body: String)

  val calls: mutable.Buffer[Call] = mutable.Buffer.empty

  def post(url: String, headers: Map[String, String], data: String, timeout: FiniteDuration): Try[HttpResponse] = {
    calls += Call("POST", url, headers, data)
    Success(response)
  }

  def postBytes(
    url: String,
    headers: Map[String, String],
    data: Array[Byte],
    timeout: FiniteDuration
  ): Try[HttpResponse] = {
    calls += Call("POST", url, headers, "")
    Success(response)
  }

  def postMultipart(
    url: String,
    headers: Map[String, String],
    data: Seq[MultipartPart],
    timeout: FiniteDuration
  ): Try[HttpResponse] = {
    calls += Call("POST", url, headers, "")
    Success(response)
  }

  def get(url: String, headers: Map[String, String], timeout: FiniteDuration): Try[HttpResponse] = {
    calls += Call("GET", url, headers, "")
    Success(response)
  }

  def postRaw(
    url: String,
    headers: Map[String, String],
    data: String,
    timeout: FiniteDuration
  ): Try[HttpRawResponse] = {
    calls += Call("POST", url, headers, data)
    Success(raw)
  }

  def lastJson: ujson.Value = ujson.read(calls.last.body)
}
