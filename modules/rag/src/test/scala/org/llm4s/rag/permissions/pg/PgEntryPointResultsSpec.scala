package org.llm4s.rag.permissions.pg

import org.llm4s.rag.permissions.{ PrincipalId, UserAuthorization }
import org.llm4s.security.Secret
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** #3015: the permission entry points answer bad input with a `Left`, never an exception, and echo no credential. */
class PgEntryPointResultsSpec extends AnyFlatSpec with Matchers with EitherValues {

  "PgSearchIndex.fromJdbcUrl" should "refuse a port that is no port, without echoing the URL's password" in {
    val refused =
      PgSearchIndex.fromJdbcUrl("jdbc:postgresql://db:99999999999/app?password=hunter2", "u", Secret("p"))
    refused.left.value.message should include("port")
    (refused.left.value.message should not).include("hunter2")
  }

  it should "not echo an invalid URL's query" in {
    val refused = PgSearchIndex.fromJdbcUrl("jdbc:mysql://db/app?password=hunter2", "u", Secret("p"))
    (refused.left.value.message should not).include("hunter2")
  }

  "PrincipalId.userOf and groupOf" should "return a ValidationError where user and group throw" in {
    PrincipalId.userOf(0).isLeft shouldBe true
    PrincipalId.groupOf(-1).isLeft shouldBe true
    PrincipalId.userOf(7) shouldBe Right(PrincipalId(7))
    PrincipalId.groupOf(7) shouldBe Right(PrincipalId(-7))
  }

  "UserAuthorization.forUserOf" should "refuse a group as the user, and a user among the groups" in {
    UserAuthorization.forUserOf(PrincipalId(-1)).isLeft shouldBe true
    UserAuthorization.forUserOf(PrincipalId(1), Set(PrincipalId(2))).isLeft shouldBe true
    UserAuthorization.forUserOf(PrincipalId(1), Set(PrincipalId(-2))).map(_.principalIds) shouldBe
      Right(Set(PrincipalId(1), PrincipalId(-2)))
  }

  "PgCollectionStore" should "refuse a table name that is no SQL identifier" in {
    an[IllegalArgumentException] should be thrownBy new PgCollectionStore(() => null, "vectors; DROP TABLE x")
  }
}
