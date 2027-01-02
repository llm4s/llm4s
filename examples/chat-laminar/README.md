# Laminar chat sample

JDK 21 and sbt. From this directory:

    sbt ui/fastLinkJS server/run      # offline, with a fake model
    CHAT_LIVE=1 sbt server/run        # with Ollama
    sbt server/test

Then open http://localhost:8080.

![The chat showing a tool call](screenshot.png)
