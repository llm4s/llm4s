package org.llm4s.rag

import org.llm4s.error.ConfigurationError
import org.llm4s.types.Result
import org.llm4s.vectorstore.VectorStore
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * A pgvector build whose SQLite keyword index fails to open closes the vector store it already opened, since no
 * `RAG` is returned to close it (#4101).
 */
class RAGBackendCleanupSpec extends AnyFlatSpec with Matchers with MockFactory {

  private val failure: Result[Int] = Left(ConfigurationError("cannot open the keyword index"))

  "RAG.closingOnFailure" should "close the store and return the error when the build failed" in {
    val store = stub[VectorStore]

    RAG.closingOnFailure(store, failure) shouldBe failure

    (store.close _).verify()
  }

  it should "leave the store open when the build succeeded" in {
    val store = stub[VectorStore]

    RAG.closingOnFailure(store, Right(1)) shouldBe Right(1)

    (store.close _).verify().never()
  }

  it should "return the build's error when closing the store throws" in {
    val store = stub[VectorStore]
    (store.close _).when().throws(new RuntimeException("pool already closed"))

    RAG.closingOnFailure(store, failure) shouldBe failure
  }
}
