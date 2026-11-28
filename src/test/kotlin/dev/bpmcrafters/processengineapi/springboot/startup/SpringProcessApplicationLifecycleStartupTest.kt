package dev.bpmcrafters.processengineapi.springboot.startup

import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.springboot.lifecycle.ProcessApplicationLifecycleAutoConfiguration
import dev.bpmcrafters.processengineapi.springboot.lifecycle.TaskSubscriptionRegistrationEvent
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.event.EventListener

internal class SpringProcessApplicationLifecycleStartupTest {

  @Test
  fun `starts the lifecycle with an adapter configured after the bridge`() {
    SpringApplicationBuilder(LateAdapterApplication::class.java)
      .web(WebApplicationType.NONE)
      .logStartupInfo(false)
      .run().use { context ->
        assertThat(context.getBean(ProcessApplicationLifecycle::class.java).getPhase())
          .isEqualTo(ProcessApplicationPhase.RUNNING)
        assertThat(context.getBean(SubscriptionRegistrationRecorder::class.java).subscriptions)
          .containsExactly(context.getBean(TaskSubscriptionApi::class.java))
      }
  }

  @Test
  fun `fails startup when the lifecycle remains inactive despite having a subscription API`() {
    val lifecycle = mock<ProcessApplicationLifecycle>()
    whenever(lifecycle.getPhase()).thenReturn(ProcessApplicationPhase.NOT_STARTED)

    assertThatExceptionOfType(IllegalStateException::class.java)
      .isThrownBy {
        SpringApplicationBuilder(LateAdapterApplication::class.java)
          .web(WebApplicationType.NONE)
          .logStartupInfo(false)
          .initializers({ it.beanFactory.registerSingleton("processApplicationLifecycle", lifecycle) })
          .run()
          .close()
      }
      .withStackTraceContaining("Process application lifecycle must reach RUNNING before application readiness")
      .withStackTraceContaining("current phase is NOT_STARTED")
    verify(lifecycle).transitionTo(eq(ProcessApplicationPhase.RUNNING), any())
  }

  @Test
  fun `starts without a subscription API`() {
    SpringApplicationBuilder(BridgeOnlyApplication::class.java)
      .web(WebApplicationType.NONE)
      .logStartupInfo(false)
      .run().use { context ->
        assertThat(context.getBean(ProcessApplicationLifecycle::class.java).getPhase())
          .isEqualTo(ProcessApplicationPhase.NOT_STARTED)
      }
  }

  @Configuration(proxyBeanMethods = false)
  @ImportAutoConfiguration(ProcessApplicationLifecycleAutoConfiguration::class)
  class BridgeOnlyApplication

  @Configuration(proxyBeanMethods = false)
  @ImportAutoConfiguration(ProcessApplicationLifecycleAutoConfiguration::class, LateAdapterAutoConfiguration::class)
  class LateAdapterApplication {

    @Bean
    fun registrationRecorder(): SubscriptionRegistrationRecorder = SubscriptionRegistrationRecorder()
  }

  class SubscriptionRegistrationRecorder {

    val subscriptions = mutableListOf<TaskSubscriptionApi>()

    @EventListener
    fun onRegistration(event: TaskSubscriptionRegistrationEvent) {
      subscriptions += event.getTaskSubscriptionApi()
    }
  }

  @AutoConfiguration(after = [ProcessApplicationLifecycleAutoConfiguration::class])
  class LateAdapterAutoConfiguration {

    @Bean
    fun taskSubscriptionApi(): TaskSubscriptionApi = mock()
  }
}
