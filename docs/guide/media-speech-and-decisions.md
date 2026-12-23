---
layout: page
title: Media, Speech and Decisions
description: "LLM4S clients beyond chat: generate and process images, speech-to-text and text-to-speech, and typed decisions from the Jev model."
search_title: "Images, speech and Jev decisions in Scala with LLM4S"
parent: User Guide
nav_order: 350
has_children: true
type: guide
---

# Media, Speech and Decisions

Clients that are not chat models, each in its own module. To send an image or a document to a chat model, see
[Multimodal Content](multimodal) under [Calling Models](core).
{: .fs-6 .fw-300 }

- **[Image Generation](image-generation)** - Generate images with OpenAI GPT Image, Stability AI, Hugging Face or a Stable Diffusion server
- **[Image Processing and Vision](image-processing)** - Resize, crop and convert images locally, or ask an OpenAI, Anthropic or Gemini vision model about them
- **[Speech](speech)** - Speech-to-text (STT) and text-to-speech (TTS), local and cloud
- **[STT Domain Model](stt-domain-model)** - `STTOptions`, `WordTimestamp`, `Transcription` and the `STTError` cases
- **[Jev decision model](jev)** - Ask TypeSafe's Jev typed questions (Noul, Choice, Score) and get typed answers: a decision client, not a chat model
