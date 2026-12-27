package org.llm4s.rag.loader

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SourceConnectorTypesSpec extends AnyFlatSpec with Matchers {

  "Readers.restricted" should "answer Nobody, never Unrestricted, for a lookup that found no one" in {
    Readers.restricted(Set.empty, Set.empty) shouldBe Readers.Nobody
    Readers.restricted(Set("ann"), Set.empty) should matchPattern { case Readers.Restricted(_, _) => }
    Readers.restricted(Set.empty, Set("staff")) should matchPattern { case Readers.Restricted(_, _) => }
  }

  "ChangePage.completesFullListing" should "hold only on the last page of a full round" in {
    def page(listing: Listing, hasMore: Boolean) = ChangePage(Seq.empty, SyncCursor("c"), listing, hasMore)
    page(Listing.Full, hasMore = false).completesFullListing shouldBe true
    page(Listing.Full, hasMore = true).completesFullListing shouldBe false
    page(Listing.Incremental, hasMore = false).completesFullListing shouldBe false
  }

  "DocumentRef.toVersion" should "take the etag as the version, and have none without it" in {
    val ref = DocumentRef("id", "a/b.TXT", lastModified = Some(5L), etag = Some("e1"))
    ref.toVersion shouldBe Some(DocumentVersion("e1", Some(5L), Some("e1")))
    ref.copy(etag = None).toVersion shouldBe None
    ref.extension shouldBe Some("txt")
    ref.filename shouldBe "b.TXT"
  }

  "DocumentVersion" should "differ by content hash alone" in {
    val version = DocumentVersion.fromContent("text", Some(1L))
    version.isDifferentFrom(DocumentVersion.fromContent("text", Some(2L))) shouldBe false
    version.isDifferentFrom(DocumentVersion.fromContent("other", Some(1L))) shouldBe true
  }

  "DocumentSource.fromIterator" should "list and read through its functions" in {
    val ref = DocumentRef("id", "readme")
    val source =
      DocumentSource.fromIterator("test", Iterator(Right(ref)), r => Right(RawDocument(r, Array[Byte](1, 2))))
    source.listDocuments().toList shouldBe List(Right(ref))
    source.readDocument(ref).map(_.length) shouldBe Right(2)
    source.readDocumentStream(ref).map(_.readAllBytes().toList) shouldBe Right(List[Byte](1, 2))
    source.description shouldBe "test"
    source.estimatedCount shouldBe None
    ref.extension shouldBe None
    ref.filename shouldBe "readme"
  }
}
