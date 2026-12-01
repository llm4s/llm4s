package org.llm4s.spring.aiservices.app;

import org.springframework.boot.autoconfigure.AutoConfigurationPackage;
import org.springframework.context.annotation.Configuration;

/** Stands for an application's {@code @SpringBootApplication} class: it makes this package the one scanned. */
@Configuration
@AutoConfigurationPackage
public class GreeterApplication {}
