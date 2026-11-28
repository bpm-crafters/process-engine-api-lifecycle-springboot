package dev.bpmcrafters.processengineapi.springboot.lifecycle

import dev.bpmcrafters.processengineapi.Empty
import dev.bpmcrafters.processengineapi.MetaInfo
import dev.bpmcrafters.processengineapi.MetaInfoAware
import dev.bpmcrafters.processengineapi.impl.lifecycle.DefaultProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleContext
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycleParticipant
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.task.SubscribeForTaskCmd
import dev.bpmcrafters.processengineapi.task.TaskSubscription
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi
import dev.bpmcrafters.processengineapi.task.UnsubscribeFromTaskCmd
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalStateException
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.getBean
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.annotation.Bean
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.util.concurrent.CompletableFuture

internal class SpringProcessApplicationLifecycleIntegrationTest {

  @Test
  fun `repeated startup is idempotent while running and rejected after shutdown`() {
    SpringApplicationBuilder(TestApplication::class.java)
      .web(WebApplicationType.NONE)
      .logStartupInfo(false)
      .run().use { context ->
        val lifecycle = context.getBean<ProcessApplicationLifecycle>()
        val driver = context.getBean<SpringProcessApplicationLifecycleDriver>()
        val entries = context.getBean<PhaseRecorder>().entries
        val startupEntries = entries.toList()

        driver.startLifecycle()

        assertThat(entries).containsExactlyElementsOf(startupEntries)
        assertThat(driver.isRunning).isTrue()

        context.stop()
        val shutdownEntries = entries.toList()
        context.start()
        assertThatIllegalStateException().isThrownBy { driver.startLifecycle() }
          .withMessageContaining("fresh lifecycle or application context")

        assertThat(entries).containsExactlyElementsOf(shutdownEntries)
        assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.STOPPED)
        assertThat(driver.isRunning).isFalse()
      }
  }

  @Test
  fun `reaches stopped when a stopping participant fails`() {
    val lifecycle = DefaultProcessApplicationLifecycle()
    val calls = mutableListOf<String>()
    lifecycle.register(participant(ProcessApplicationPhase.STOPPING) {
      calls += "stopping"
      throw IllegalStateException("stop failed")
    })
    lifecycle.register(participant(ProcessApplicationPhase.STOPPED) { calls += "stopped" })
    val taskSubscriptionApiProvider = mock<ObjectProvider<TaskSubscriptionApi>>()
    whenever(taskSubscriptionApiProvider.ifAvailable).thenReturn(TestTaskSubscriptionApi())
    val driver = SpringProcessApplicationLifecycleDriver(lifecycle, taskSubscriptionApiProvider)

    driver.startLifecycle()

    var callbackCalled = false
    assertThatIllegalStateException().isThrownBy { driver.stop(Runnable { callbackCalled = true }) }
      .withMessage("One or more lifecycle participants failed during shutdown")
    assertThat(callbackCalled).isTrue()
    assertThat(driver.isRunning).isFalse()
    assertThat(calls).containsExactly("stopping", "stopped")
    assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.STOPPED)
  }

  @ParameterizedTest
  @ValueSource(booleans = [false, true])
  fun `rolls back when Spring Boot startup fails`(rollbackFails: Boolean) {
    val lifecycle = DefaultProcessApplicationLifecycle()
    val calls = mutableListOf<String>()
    val startupFailure = IllegalStateException("startup failed")
    val rollbackFailure = IllegalStateException("rollback failed")
    lifecycle.register(participant(ProcessApplicationPhase.INFRASTRUCTURE_READY) { calls += "infrastructure" })
    lifecycle.register(participant(ProcessApplicationPhase.SUBSCRIPTION_REGISTRATION) { throw startupFailure })
    lifecycle.register(participant(ProcessApplicationPhase.STOPPING) { context ->
      assertThat(context.getStartupFailure()).isSameAs(startupFailure)
      calls += "stopping"
      if (rollbackFails) throw rollbackFailure
    })
    lifecycle.register(participant(ProcessApplicationPhase.STOPPED) { calls += "stopped" })

    val failure = catchThrowable {
      SpringApplicationBuilder(TestApplication::class.java)
        .web(WebApplicationType.NONE)
        .logStartupInfo(false)
        .initializers({ it.beanFactory.registerSingleton("processApplicationLifecycle", lifecycle) })
        .run()
        .close()
    }

    assertThat(failure).isSameAs(startupFailure)
    assertThat(calls).containsExactly("infrastructure", "stopping", "stopped")
    assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.STOPPED)
    if (rollbackFails) {
      assertThat(startupFailure.suppressed).singleElement().satisfies({ suppressed ->
        assertThat(suppressed).hasMessage("One or more lifecycle participants failed during shutdown")
        assertThat(suppressed.suppressed).containsExactly(rollbackFailure)
      })
    } else {
      assertThat(startupFailure.suppressed).isEmpty()
    }
  }

  @Test
  fun `starts and stops participants in integer phase order`() {
    val context = SpringApplicationBuilder(TestApplication::class.java)
      .web(WebApplicationType.NONE)
      .logStartupInfo(false)
      .run()

    val recorder = context.getBean<PhaseRecorder>()
    assertThat(recorder.entries).containsExactly(
      "before-infrastructure",
      "infrastructure",
      "before-registration",
      "registration",
      "before-subscriptions-registered",
      "subscriptions-registered",
      "before-running",
      "running"
    )

    context.close()

    assertThat(recorder.entries).containsExactly(
      "before-infrastructure",
      "infrastructure",
      "before-registration",
      "registration",
      "before-subscriptions-registered",
      "subscriptions-registered",
      "before-running",
      "running",
      "before-stopping",
      "stopping",
      "before-stopped",
      "stopped"
    )
  }

  @SpringBootApplication
  class TestApplication {

    @Bean
    fun taskSubscriptionApi(): TaskSubscriptionApi = TestTaskSubscriptionApi()

    @Bean
    fun phaseRecorder(lifecycle: ProcessApplicationLifecycle): PhaseRecorder = PhaseRecorder(lifecycle)
  }

  class PhaseRecorder(lifecycle: ProcessApplicationLifecycle) {

    val entries = mutableListOf<String>()

    init {
      register(lifecycle, ProcessApplicationPhase.NOT_STARTED + 1, "before-infrastructure")
      register(lifecycle, ProcessApplicationPhase.INFRASTRUCTURE_READY, "infrastructure")
      register(lifecycle, ProcessApplicationPhase.INFRASTRUCTURE_READY + 1, "before-registration")
      register(lifecycle, ProcessApplicationPhase.SUBSCRIPTION_REGISTRATION, "registration")
      register(lifecycle, ProcessApplicationPhase.SUBSCRIPTION_REGISTRATION + 1, "before-subscriptions-registered")
      register(lifecycle, ProcessApplicationPhase.SUBSCRIPTIONS_REGISTERED, "subscriptions-registered")
      register(lifecycle, ProcessApplicationPhase.SUBSCRIPTIONS_REGISTERED + 1, "before-running")
      register(lifecycle, ProcessApplicationPhase.RUNNING, "running")
      register(lifecycle, ProcessApplicationPhase.RUNNING + 1, "before-stopping")
      register(lifecycle, ProcessApplicationPhase.STOPPING, "stopping")
      register(lifecycle, ProcessApplicationPhase.STOPPING + 1, "before-stopped")
      register(lifecycle, ProcessApplicationPhase.STOPPED, "stopped")
    }

    private fun register(lifecycle: ProcessApplicationLifecycle, phase: Int, entry: String) {
      lifecycle.register(object : ProcessApplicationLifecycleParticipant {
        override fun getPhase(): Int = phase

        override fun onPhase(context: ProcessApplicationLifecycleContext) {
          entries += entry
        }
      })
    }
  }

  class TestTaskSubscriptionApi : TaskSubscriptionApi {

    override fun subscribeForTask(cmd: SubscribeForTaskCmd): CompletableFuture<TaskSubscription> =
      CompletableFuture.failedFuture(UnsupportedOperationException())

    override fun unsubscribe(cmd: UnsubscribeFromTaskCmd): CompletableFuture<Empty> =
      CompletableFuture.failedFuture(UnsupportedOperationException())

    override fun meta(instance: MetaInfoAware): MetaInfo = object : MetaInfo {}

    override fun getSupportedRestrictions(): Set<String> = emptySet()
  }

  private fun participant(
    phase: Int,
    action: (ProcessApplicationLifecycleContext) -> Unit
  ): ProcessApplicationLifecycleParticipant = object : ProcessApplicationLifecycleParticipant {
    override fun getPhase(): Int = phase

    override fun onPhase(context: ProcessApplicationLifecycleContext) {
      action(context)
    }
  }
}
