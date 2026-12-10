package org.llm4s.samples.dashboard.repro

import termflow.tui.TuiRuntime

/**
 * A TermFlow chat transcript with no model behind it, for reproducing rendering problems: `seed` adds bursts of
 * canned turns and any other text a fake turn, so a long transcript's scrolling and wrapping can be checked.
 *
 * Run with:
 * `sbt "samples/runMain org.llm4s.samples.dashboard.repro.ProviderChatRenderReproMain"`
 */

@main
def ProviderChatRenderReproMain(): Unit =
  TuiRuntime.run(ProviderChatRenderReproApp.App)
