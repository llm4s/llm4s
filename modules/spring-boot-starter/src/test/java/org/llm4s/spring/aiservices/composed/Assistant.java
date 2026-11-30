package org.llm4s.spring.aiservices.composed;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.llm4s.spring.AiService;

/** A composed annotation carrying {@code @AiService}, which is not supported: startup must fail, saying so. */
@AiService
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Assistant {}
