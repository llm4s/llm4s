package org.llm4s.agent.testkit

import org.llm4s.agent.encryption.EncryptingLiveRelay
import org.llm4s.agent.graph.{ InMemoryLiveRelay, LiveRelay, RelaySettings }
import org.scalatest.flatspec.AnyFlatSpec

/** Encryption above a relay changes nothing its subscribers can observe of it (#3458). */
class EncryptingLiveRelayContractSpec extends AnyFlatSpec with LiveRelayContract {
  protected def newRelay(settings: RelaySettings): LiveRelay =
    EncryptingLiveRelay(new InMemoryLiveRelay(settings), ContractKeys.keys)
}
