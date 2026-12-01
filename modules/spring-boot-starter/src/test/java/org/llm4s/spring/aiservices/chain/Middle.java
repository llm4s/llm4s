package org.llm4s.spring.aiservices.chain;

import org.llm4s.spring.AiService;

/** The middle of the chain: extended by {@link Leaf}, but not primary, so it is injected by name. */
@AiService
public interface Middle extends Root {}
