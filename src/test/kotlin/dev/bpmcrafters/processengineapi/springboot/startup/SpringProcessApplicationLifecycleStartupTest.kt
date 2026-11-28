package dev.bpmcrafters.processengineapi.springboot.startup

import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.springboot.lifecycle.*
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
import org.junit.jupiter.api.Test
import org.mockito.kotlin.*
import org.springframework.beans.factory.getBean
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.event.ApplicationStartedEvent
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.event.EventListener
import org.springframework.context.event.SimpleApplicationEventMulticaster
import org.springframework.context.support.AbstractApplicationContext.APPLICATION_EVENT_MULTICASTER_BEAN_NAME
import java.util.*

internal class SpringProcessApplicationLifecycleStartupTest {

  @Test
  fun `child startup and shutdown leave the inherited lifecycle running in the parent`() {
    SpringApplicationBuilder(LateAdapterApplication::class.java)
      .web(WebApplicationType.NONE)
      .logStartupInfo(false)
      .run().use { parent ->
        val lifecycle = parent.getBean<ProcessApplicationLifecycle>()
        val subscriptions = parent.getBean<TaskSubscriptionApi>()
        val driver = parent.getBean<SpringProcessApplicationLifecycleDriver>()

        SpringApplicationBuilder(BridgeOnlyApplication::class.java)
          .parent(parent)
          .web(WebApplicationType.NONE)
          .logStartupInfo(false)
          .run().use { child ->
            assertThat(child.getBean<ProcessApplicationLifecycle>()).isSameAs(lifecycle)
            assertThat(child.getBean<TaskSubscriptionApi>()).isSameAs(subscriptions)
            assertThat(child.getBeansOfType(SpringProcessApplicationLifecycleDriver::class.java)).isEmpty()
            assertThat(child.getBeansOfType(SpringProcessApplicationLifecycleEventPublisher::class.java)).isEmpty()
            assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.RUNNING)
          }

        val recorder = parent.getBean<SubscriptionRegistrationRecorder>()
        assertThat(recorder.subscriptions).containsExactly(subscriptions)
        assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.RUNNING)
        assertThat(driver.isRunning).isTrue()
      }
  }

  @Test
  fun `child startup event does not start an idle parent lifecycle`() {
    AnnotationConfigApplicationContext(LateAdapterApplication::class.java).use { parent ->
      val lifecycle = parent.getBean<ProcessApplicationLifecycle>()
      val driver = parent.getBean<SpringProcessApplicationLifecycleDriver>()
      assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.NOT_STARTED)

      SpringApplicationBuilder(BridgeOnlyApplication::class.java)
        .parent(parent)
        .web(WebApplicationType.NONE)
        .logStartupInfo(false)
        .run().use {
          assertThat(lifecycle.getPhase()).isEqualTo(ProcessApplicationPhase.NOT_STARTED)
          assertThat(driver.isRunning).isFalse()
        }
    }
  }

  @Test
  fun `starts the lifecycle with an adapter configured after the bridge`() {
    SpringApplicationBuilder(LateAdapterApplication::class.java)
      .web(WebApplicationType.NONE)
      .logStartupInfo(false)
      .run().use { context ->
        assertThat(context.getBean<ProcessApplicationLifecycle>().getPhase())
          .isEqualTo(ProcessApplicationPhase.RUNNING)
        assertThat(context.getBean<SubscriptionRegistrationRecorder>().subscriptions)
          .containsExactly(context.getBean<TaskSubscriptionApi>())
      }
  }

  @Test
  fun `runs lifecycle startup and phase listeners inline with an asynchronous multicaster`() {
    val queuedTasks = ArrayDeque<Runnable>()

    SpringApplicationBuilder(LateAdapterApplication::class.java)
      .web(WebApplicationType.NONE)
      .logStartupInfo(false)
      .initializers({ context ->
        val multicaster = SimpleApplicationEventMulticaster(context.beanFactory)
        multicaster.setTaskExecutor { queuedTasks.addLast(it) }
        context.beanFactory.registerSingleton(APPLICATION_EVENT_MULTICASTER_BEAN_NAME, multicaster)
      })
      .run().use { context ->
        val recorder = context.getBean<SubscriptionRegistrationRecorder>()
        assertThat(context.getBean<ProcessApplicationLifecycle>().getPhase()).isEqualTo(ProcessApplicationPhase.RUNNING)
        val subscriptions = context.getBean<TaskSubscriptionApi>()
        assertThat(recorder.subscriptions).containsExactly(subscriptions)
        assertThat(recorder.subscriptionsAtEndOfRegistration).containsExactly(subscriptions)
        assertThat(recorder.applicationStarted).isFalse()

        generateSequence(queuedTasks::pollFirst).forEach(Runnable::run)
        assertThat(recorder.applicationStarted).isTrue()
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
        assertThat(context.getBean<ProcessApplicationLifecycle>().getPhase())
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
    var subscriptionsAtEndOfRegistration = emptyList<TaskSubscriptionApi>()
      private set
    var applicationStarted = false
      private set

    @EventListener
    fun onRegistration(event: TaskSubscriptionRegistrationEvent) {
      subscriptions += event.getTaskSubscriptionApi()
    }

    @EventListener(TaskSubscriptionsRegisteredEvent::class)
    fun onRegistrationComplete() {
      subscriptionsAtEndOfRegistration = subscriptions.toList()
    }

    @EventListener(ApplicationStartedEvent::class)
    fun onApplicationStarted() {
      applicationStarted = true
    }
  }

  @AutoConfiguration(after = [ProcessApplicationLifecycleAutoConfiguration::class])
  class LateAdapterAutoConfiguration {

    @Bean
    fun taskSubscriptionApi(): TaskSubscriptionApi = mock()
  }
}
