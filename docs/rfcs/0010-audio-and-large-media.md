---
layout: page
title: "RFC 0010: Audio content and media over 5 MiB"
description: "How audio reaches models as a ContentPart.Audio case added in a 1.x minor release, and how private media over 5 MiB is sent by reference."
parent: RFCs
grand_parent: Reference
nav_exclude: true
cites_issues: all
type: project
---

# RFC 0010: Audio content and media over 5 MiB

- **Status:** Accepted; amended 2026-12-06: audio ships in a 1.x minor release
- **Author(s):** llm4s maintainers
- **Tracking issue:** [#3154](https://github.com/llm4s/llm4s/issues/3154)
- **Pull request:** the epic #3137 multimodal PR

## Summary

llm4s adds `ContentPart.Audio`, a new case of the sealed `ContentPart`, in a 1.x minor release (amended 2026-12-06;
as first accepted, this RFC had audio wait for 2.0). Large private media (over the 5 MiB inline bound) goes by reference: a URL the provider fetches, or a
`MediaSource.ProviderFile` uploaded to the provider's Files API. Each provider adds file references as an internal
change, with no new API.

**Amendment, 2026-12-06.** The maintainers decided that `ContentPart.Audio` ships in a 1.x minor release and does not
wait for 2.0. `ContentPart` is a sealed type that the 1.0.0
[compatibility policy](../reference/compatibility-policy#sealed-types-that-may-gain-a-case) lists among those that
"may gain a case in a minor release, 1.x included", with users told that a match on one "needs a default case". This
RFC first read the policy more strictly than it is written. The design of the case is unchanged; the migration note is
[`ContentPart` gains an `Audio` case](../reference/migration#contentpart-gains-an-audio-case-3154).

## Motivation

`ContentPart` is `Text | Image | Document`. `MediaType` defines WAV, MP3, FLAC and Ogg, but no part carries them, so
OpenAI `input_audio`, Gemini audio `inlineData` and `llm4s-speech` output cannot reach a model. Separately, the 5 MiB
inline bound applies to every `client.complete`, and Anthropic and OpenAI images have no file route, so a 10 MB private
PDF cannot be sent to Anthropic at all ([#3154](https://github.com/llm4s/llm4s/issues/3154)).

## Detailed design

**Audio.** In a 1.x minor release: `final case class Audio(source: MediaSource, mediaType: AudioMediaType)` beside `Image`
and `Document`, encoded by OpenAI (`input_audio`), Gemini and Vertex AI (`inlineData` / `fileData`) and the
openai-compatible dialects that declare it, and refused with `UnsupportedContentPartError` everywhere else.
`ContentPartContract` gains its cases.

**Media over 5 MiB.** The bound stays one value for every part, wherever it is built. The stored-JSON codec enforces
it too, so a per-call bound would produce parts a checkpoint cannot read back. Larger media is sent by reference:
- `MediaSource.Url` where the provider fetches web URLs;
- `MediaSource.ProviderFile` for a file uploaded to the provider. Anthropic (Files API) and OpenAI images (`file_id`)
  gain encoders for it in their modules. That is an internal change to each client, tracked as a follow-up of #3154,
  and needs no new type.

## Alternatives

- **Hold `ContentPart.Audio` for 2.0.** This RFC first chose it, and rejected a 1.x minor release: the case is binary
  compatible, but a `match` on `ContentPart` with no default case is reported as not exhaustive, which `-Werror`
  turns into an error, and the RFC took the compatibility policy to rule that out for a `@Stable` type in 1.x.
  The policy does not: it lists `ContentPart` among the sealed types that may gain a case in a minor release, and asks
  for a default case. Rejected by the amendment of 2026-12-06, since waiting would keep audio from every 1.x user for
  a break the policy had already announced.
- **Carry audio as a `Document` with an audio `MediaType`.** `Document` takes a `DocumentMediaType`, so the media
  type hierarchy would need widening. Every provider's document encoder would then have to tell audio from documents,
  and a provider that sends documents but not audio could silently send an audio file as a PDF-like attachment.
  Rejected: it trades a visible source break for an invisible behaviour hazard.
- **An `@Experimental` audio part outside the sealed trait** (for example a separate `AudioPart` that only some
  clients take). This would need a parallel path through `Message`, the codecs and every provider. Rejected as more
  surface than the sealed case it would duplicate.

## Compatibility impact

- **Modules and tiers:** `llm4s-core` (`@Stable` `ContentPart`), in a 1.x minor release.
- **Binary / source / behaviour / wire formats:** binary compatible. A `match` on `ContentPart` without a default
  case is reported as not exhaustive, as the policy says of a sealed type that may gain a case. The new case's JSON
  (`"type": "audio"`) is refused by a reader from before the release that adds it.
