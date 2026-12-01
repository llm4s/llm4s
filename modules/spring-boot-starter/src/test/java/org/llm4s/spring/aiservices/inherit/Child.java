package org.llm4s.spring.aiservices.inherit;

import org.llm4s.spring.AiService;

/** A service extending another; its bean is also a {@link Parent}, which must not stand in for Parent's own. */
@AiService
public interface Child extends Parent {}
