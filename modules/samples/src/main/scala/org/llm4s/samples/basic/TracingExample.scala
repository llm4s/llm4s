package org.llm4s.samples.basic

import org.llm4s.types.ProviderModelTypes.ModelName
import org.llm4s.config.Llm4sConfig
import org.llm4s.llmconnect.config.TracingSettings
import org.llm4s.llmconnect.model.TokenUsage
import org.llm4s.trace.{ NoOpTracing, Tracing, TraceEvent, TracingComposer, TracingMode }
import org.slf4j.LoggerFactory

/**
 * The tracing API without a model: custom and completion events traced to the console, then tracers composed,
 * filtered to errors only and transformed to add metadata.
 */
object TracingExample {
  private val logger = LoggerFactory.getLogger(getClass)

  def main(args: Array[String]): Unit = {
    logger.info("Enhanced Tracing Example")
    logger.info("=" * 50)
    val result = for {
      settings <- Llm4sConfig.tracing()
      _ = {
        logger.info("1. Basic Enhanced Tracing")
        val basicTracer = Tracing.fromSettings(settings.withMode(TracingMode.Console)).getOrElse(new NoOpTracing())

        val agentEvent = TraceEvent.CustomEvent(
          "query_received",
          ujson.Obj("query" -> "What's the weather like?", "tools" -> ujson.Arr("weather", "calculator"))
        )

        val completionEvent = TraceEvent.CompletionReceived(
          id = "test-123",
          model = ModelName("gpt-5.6-terra"),
          toolCalls = 2,
          content = "I'll check the weather for you."
        )

        // Trace events
        basicTracer.traceEvent(agentEvent)
        basicTracer.traceEvent(completionEvent)

        val (consoleTracer: Tracing, noOpTracer: Tracing) = example2(settings, agentEvent)

        example3(agentEvent, consoleTracer)
        example4(consoleTracer)
        example5(consoleTracer, noOpTracer)
        example6(basicTracer, agentEvent)
        example7(settings)
        example8()
      }
    } yield ()
    result.fold(err => logger.error(s"Error: ${err.formatted}"), identity)
  }

  private def example2(settings: TracingSettings, agentEvent: TraceEvent) = {
    // Example 2: Composed tracing (multiple tracers)
    logger.info("2. Composed Tracing (Console + NoOp)")
    val consoleTracer  = Tracing.fromSettings(settings.withMode(TracingMode.Console)).getOrElse(new NoOpTracing())
    val noOpTracer     = Tracing.fromSettings(settings.withMode(TracingMode.NoOp)).getOrElse(new NoOpTracing())
    val composedTracer = TracingComposer.combine(consoleTracer, noOpTracer)

    composedTracer.traceEvent(agentEvent)
    (consoleTracer, noOpTracer)
  }

  private def example3(agentEvent: TraceEvent, consoleTracer: Tracing) = {
    // Example 3: Filtered tracing (only error events)
    logger.info("3. Filtered Tracing (Only Errors)")
    val errorOnlyTracer = TracingComposer.filter(consoleTracer) { event =>
      event.isInstanceOf[TraceEvent.ErrorOccurred]
    }

    // This won't be traced (not an error)
    errorOnlyTracer.traceEvent(agentEvent)

    // This will be traced (is an error)
    val errorEvent = TraceEvent.ErrorOccurred.of(new RuntimeException("Test error"), "Enhanced tracing example")
    errorOnlyTracer.traceEvent(errorEvent)
  }

  private def example4(consoleTracer: Tracing) = {
    // Example 4: Transformed tracing (add metadata)
    logger.info("4. Transformed Tracing (Add Metadata)")
    val transformedTracer = TracingComposer.transform(consoleTracer) {
      case e: TraceEvent.CustomEvent =>
        TraceEvent.CustomEvent(
          name = s"[ENHANCED] ${e.name}",
          data = ujson.Obj.from(e.data.obj.toSeq :+ ("enhanced" -> true))
        )
      case other => other
    }

    val customEvent = TraceEvent.CustomEvent("test", ujson.Obj("value" -> 42))
    transformedTracer.traceEvent(customEvent)
  }

  private def example5(consoleTracer: Tracing, noOpTracer: Tracing) = {
    // Example 5: Complex composition
    logger.info("5. Complex Composition")
    val complexTracer = TracingComposer.combine(
      consoleTracer,
      TracingComposer.filter(noOpTracer) {
        _.isInstanceOf[TraceEvent.CompletionReceived]
      },
      TracingComposer.transform(consoleTracer) {
        case e: TraceEvent.TokenUsageRecorded =>
          TraceEvent.TokenUsageRecorded(
            usage = e.usage,
            model = ModelName(s"[COST] ${e.model}"),
            operation = e.operation
          )
        case other => other
      }
    )

    val tokenEvent = TraceEvent.TokenUsageRecorded(
      usage = TokenUsage(10, 20, 30),
      model = ModelName("gpt-5.6-terra"),
      operation = "completion"
    )
    complexTracer.traceEvent(tokenEvent)
  }

  private def example6(basicTracer: Tracing, agentEvent: TraceEvent): Unit = {
    // Example 6: Error handling
    logger.info("6. Error Handling")
    val result = basicTracer.traceEvent(agentEvent)
    result match {
      case Right(_)    => logger.info("Tracing successful")
      case Left(error) => logger.error(s"Tracing failed: ${error.message}")
    }
  }

  private def example7(settings: TracingSettings): Unit = {
    // Example 7: Type-safe mode creation
    logger.info("7. Type-Safe Mode Creation")
    // Langfuse is a Named mode served by llm4s-observability; without keys this sample falls back to NoOp, visibly.
    val modes = Seq(TracingMode.Console, TracingMode.NoOp, TracingMode.Named("langfuse"))
    modes.foreach { mode =>
      val tracer = Tracing.fromSettings(settings.withMode(mode)).getOrElse(new NoOpTracing())
      logger.info(s"Created tracer for mode: $mode - ${tracer.getClass.getSimpleName}")
    }
  }

  private def example8(): Unit = {
    // Example 8: Environment-based configuration
    logger.info("8. Environment-Based Configuration")
    val envTracer = Llm4sConfig
      .tracing()
      .flatMap(Tracing.fromSettings)
      .getOrElse(new NoOpTracing())
    logger.info(s"Created tracer from environment: ${envTracer.getClass.getSimpleName}")

    logger.info("Enhanced Tracing Example Complete!")
    logger.info("=" * 50)
    logger.info("Key Benefits:")
    logger.info("• Type-safe events prevent typos")
    logger.info("• Composable tracers for complex scenarios")
    logger.info("• Filtering and transformation capabilities")
    logger.info("• Better error handling with Result[Unit]")
    logger.info("• Backward compatibility maintained")
  }
}
