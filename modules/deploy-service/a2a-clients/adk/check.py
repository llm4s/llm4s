"""Google ADK, with an llm4s A2A server as its remote agent. Usage: python check.py <base url>

Exits 1 if any check fails. No model and no key: ADK only passes the messages on.
The server answers "ask" with a question, "fail" with an error, "sleep:<ms>" late.
"""

import asyncio
import sys

from google.adk.agents.remote_a2a_agent import RemoteA2aAgent
from google.adk.runners import Runner
from google.adk.sessions import InMemorySessionService
from google.genai import types

CARD = f"{sys.argv[1]}/.well-known/agent-card.json"


class Conversation:
    """One ADK session with the remote agent."""

    async def start(self):
        sessions = InMemorySessionService()
        await sessions.create_session(app_name="check", user_id="u", session_id="s")
        self.runner = Runner(app_name="check", agent=RemoteA2aAgent(name="remote", agent_card=CARD), session_service=sessions)
        return self

    async def send(self, part):
        content = types.Content(role="user", parts=[part])
        return [e async for e in self.runner.run_async(user_id="u", session_id="s", new_message=content)]


def parts(events):
    return [p for e in events if e.content for p in e.content.parts or []]


def text(events):
    return "".join(p.text for p in parts(events) if p.text and not p.thought)


async def answer():
    events = await (await Conversation().start()).send(types.Part(text="hi"))
    assert "OK" in text(events), events


async def silent_tool():
    events = await (await Conversation().start()).send(types.Part(text="sleep:7000"))
    assert "slept" in text(events), events


async def two_turns():
    chat = await Conversation().start()
    for _ in range(2):
        events = await chat.send(types.Part(text="hi"))
        assert "OK" in text(events), events


async def question():
    chat = await Conversation().start()
    asked = await chat.send(types.Part(text="ask"))
    calls = [p.function_call for p in parts(asked) if p.function_call]
    assert calls and any(e.long_running_tool_ids for e in asked), asked
    reply = types.FunctionResponse(id=calls[-1].id, name=calls[-1].name, response={"result": "blue"})
    events = await chat.send(types.Part(function_response=reply))
    assert "blue" in text(events), events


async def failed_run():
    events = await (await Conversation().start()).send(types.Part(text="fail"))
    # A2A_CLIENT_ERROR is ADK failing to reach the server, which is not the failure meant here.
    assert events and events[-1].error_code != "A2A_CLIENT_ERROR", events
    assert events[-1].error_message or "fail" in text(events).lower(), events
    assert "secret detail" not in str(events), events


CHECKS = {
    "gets an answer": answer,
    "waits for a silent tool": silent_tool,
    "keeps one context for two turns": two_turns,
    "answers a question": question,
    "sees a failed run without its internal error": failed_run,
}


async def run(name, check):
    try:
        await check()
    except Exception as e:
        print(f"FAIL {name}: {type(e).__name__}: {str(e)[:500]}")
        return False
    print(f"ok   {name}")
    return True


async def main():
    results = await asyncio.gather(*(run(n, c) for n, c in CHECKS.items()))
    return 0 if all(results) else 1


sys.exit(asyncio.run(main()))
