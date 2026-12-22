package org.llm4s.agent.agui

import org.llm4s.agent.agui.AguiEvent.*

/**
 * An ordering checker written from AG-UI's rules (the events and interrupts pages) and the design's decisions 2 and 4,
 * not from the mapper: given a whole run's events, every rule it breaks.
 *
 *  - one `RUN_STARTED`, first; one terminal event (`RUN_FINISHED` or `RUN_ERROR`), last; nothing after it.
 *  - a text message is `TEXT_MESSAGE_START`, `_CONTENT`s, `_END`, with nothing else in between; a reasoning message
 *    `REASONING_START`, `REASONING_MESSAGE_START`, `_CONTENT`s, `REASONING_MESSAGE_END`, `REASONING_END`, one id.
 *  - a message id is started once; a content delta is never empty.
 *  - a tool call is `TOOL_CALL_START`, `TOOL_CALL_ARGS`, `TOOL_CALL_END`, adjacent, started once, never for a call in
 *    `answering`; a `parentMessageId` names a text message started before it.
 *  - a `TOOL_CALL_RESULT` follows its call's `TOOL_CALL_END`, unless the call is in `answering`; the tool message it
 *    mints has an id no other message has.
 *  - an interrupt `RUN_FINISHED` comes right after `STATE_SNAPSHOT` then `MESSAGES_SNAPSHOT`.
 *  - a run that ends with client calls pending started each of them after its id's last result (RFC 0017). Call ids are
 *    unique within one message only, so such a call may start again an id whose earlier call has its result.
 *  - a `STATE_DELTA` patches a state the client has: a `STATE_SNAPSHOT` comes before it (design, decision 5).
 */
object AguiOrdering:

  def violations(events: Vector[AguiEvent], answering: Set[String] = Set.empty): Vector[String] =
    val out        = Vector.newBuilder[String]
    var startedIds = Set.empty[String]
    var textIds    = Set.empty[String]
    var calls      = Set.empty[String]
    var ended      = Set.empty[String]
    var terminal   = false
    var stateSeen  = false
    var open       = Set.empty[String]
    val pending = events.lastOption.toVector.flatMap {
      case RunFinished(_, _, _, AguiOutcome.ClientTools(ids, _), _) => ids
      case _                                                        => Vector.empty
    }.toSet

    def fail(i: Int, rule: String) = out += s"#$i ${events(i).eventType}: $rule"

    if events.headOption.forall(!_.isInstanceOf[RunStarted]) then out += "the first event is not RUN_STARTED"
    var i = 0
    while i < events.length do
      val e = events(i)
      if terminal then fail(i, "after the terminal event")
      e match
        case _: RunStarted if i > 0 => fail(i, "a second RUN_STARTED")
        case _: StateSnapshot       => stateSeen = true
        case _: StateDelta          => if !stateSeen then fail(i, "a STATE_DELTA before any STATE_SNAPSHOT")
        case _: RunFinished | _: RunError =>
          terminal = true
          e match
            case RunFinished(_, _, _, AguiOutcome.ClientTools(ids, _), _) if !ids.forall(open) =>
              fail(i, s"pending client calls $ids, not all started")
            case _ => ()
          e match
            case RunFinished(_, _, _, outcome, _) if outcome.toJson("type").str == "interrupt" =>
              val before = events.slice(i - 2, i).map(_.eventType)
              if before != Vector("STATE_SNAPSHOT", "MESSAGES_SNAPSHOT") then
                fail(i, s"an interrupt outcome not after STATE_SNAPSHOT, MESSAGES_SNAPSHOT but $before")
            case _ => ()
        case TextMessageStart(id) =>
          if startedIds(id) then fail(i, s"message $id started twice")
          startedIds += id
          textIds += id
          var j = i + 1
          while j < events.length && (events(j) match
              case TextMessageContent(`id`, d) =>
                if d.isEmpty then fail(j, "an empty delta")
                true
              case _ => false
            )
          do j += 1
          if j == i + 1 then fail(i, "a text message with no content")
          if j >= events.length || events(j) != TextMessageEnd(id) then fail(i, s"text message $id not closed next")
          i = j
        case ReasoningStart(id) =>
          if startedIds(id) then fail(i, s"message $id started twice")
          startedIds += id
          if events.lift(i + 1) != Some(ReasoningMessageStart(id)) then fail(i, "not followed by its message start")
          var j = i + 2
          while j < events.length && (events(j) match
              case ReasoningMessageContent(`id`, d) =>
                if d.isEmpty then fail(j, "an empty delta")
                true
              case _ => false
            )
          do j += 1
          if events.slice(j, j + 2) != Vector(ReasoningMessageEnd(id), ReasoningEnd(id)) then
            fail(i, s"reasoning $id not closed next")
          i = j + 1
        case ToolCallStart(id, _, parent) =>
          def last = !events.drop(i + 1).exists { case ToolCallStart(`id`, _, _) => true; case _ => false }
          if calls(id) && (open(id) || !pending(id) || !last) then fail(i, s"tool call $id started twice")
          open += id
          if answering(id) then fail(i, s"tool call $id is being answered and was started again")
          parent.foreach(p => if !textIds(p) then fail(i, s"parentMessageId $p names no text message started"))
          calls += id
          events.lift(i + 1) match
            case Some(ToolCallArgs(`id`, _)) => ()
            case _                           => fail(i, "not followed by its TOOL_CALL_ARGS")
          if events.lift(i + 2) != Some(ToolCallEnd(id)) then fail(i, "not followed by its TOOL_CALL_END")
          ended += id
          i += 2
        case ToolCallResult(messageId, id, _, _) =>
          if startedIds(messageId) then fail(i, s"message $messageId minted twice")
          startedIds += messageId
          open -= id
          if !ended(id) && !answering(id) then fail(i, s"a result for tool call $id, never started")
        case _: TextMessageContent | _: TextMessageEnd | _: ReasoningMessageStart | _: ReasoningMessageContent |
            _: ReasoningMessageEnd | _: ReasoningEnd | _: ToolCallArgs | _: ToolCallEnd =>
          fail(i, "outside its message or call")
        case _ => ()
      i += 1
    if !terminal then out += "no terminal event"
    out.result()
