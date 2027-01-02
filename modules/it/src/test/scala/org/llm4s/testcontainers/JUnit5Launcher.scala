package org.llm4s.testcontainers

import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.core.{ LauncherDiscoveryRequestBuilder, LauncherFactory }
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import org.scalatest.matchers.should.Matchers

import java.io.{ PrintWriter, StringWriter }
import scala.jdk.CollectionConverters.*

/** Runs a single JUnit 5 test class through the JUnit Platform Launcher inside a ScalaTest suite. */
private[testcontainers] object JUnit5Launcher extends Matchers {

  def runSingleTest(testClass: Class[?]): Unit = {
    val request = LauncherDiscoveryRequestBuilder
      .request()
      .selectors(DiscoverySelectors.selectClass(testClass))
      .build()
    val listener = new SummaryGeneratingListener()
    val launcher = LauncherFactory.create()
    launcher.execute(request, listener)

    val summary = listener.getSummary
    val details = {
      val sw = new StringWriter()
      val pw = new PrintWriter(sw)
      summary.printFailuresTo(pw)
      pw.flush()
      sw.toString
    }
    val failureMsgs = summary.getFailures.asScala.map(f => s"${f.getTestIdentifier.getDisplayName}: ${f.getException}")
    withClue(s"JUnit 5 run for ${testClass.getName} failures: ${failureMsgs.mkString("; ")}\n$details") {
      summary.getTestsFoundCount shouldBe 1L
      summary.getTestsSucceededCount shouldBe 1L
      summary.getTestsFailedCount shouldBe 0L
      summary.getTestsSkippedCount shouldBe 0L
      summary.getTestsAbortedCount shouldBe 0L
    }
  }
}
