package dev.bpmcrafters.processengineapi.springboot.lifecycle

import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationLifecycle
import dev.bpmcrafters.processengineapi.lifecycle.ProcessApplicationPhase
import dev.bpmcrafters.processengineapi.lifecycle.TaskSubscriptionRegistrationContext
import dev.bpmcrafters.processengineapi.task.TaskSubscriptionApi
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.event.ApplicationStartedEvent
import org.springframework.context.ApplicationContext
import org.springframework.context.ApplicationContextAware
import org.springframework.context.ApplicationListener
import org.springframework.context.SmartLifecycle

/**
 * Drives the portable lifecycle from Spring Boot startup and shutdown callbacks.
 *
 * @since 2026.11.1
 */
class SpringProcessApplicationLifecycleDriver(
  private val lifecycle: ProcessApplicationLifecycle,
  private val taskSubscriptionApiProvider: ObjectProvider<TaskSubscriptionApi>
) : ApplicationListener<ApplicationStartedEvent>, ApplicationContextAware, SmartLifecycle {

  companion object {

    const val SPRING_LIFECYCLE_PHASE: Int = Int.MAX_VALUE - 1_000
  }

  @Volatile
  private var started = false

  private var owningContext: ApplicationContext? = null

  override fun setApplicationContext(applicationContext: ApplicationContext) {
    owningContext = applicationContext
  }

  override fun start() {
  }

  override fun onApplicationEvent(event: ApplicationStartedEvent) {
    if (event.applicationContext === owningContext) {
      startLifecycle()
    }
  }

  override fun supportsAsyncExecution(): Boolean = false

  @Synchronized
  fun startLifecycle() {
    check(lifecycle.getPhase() < ProcessApplicationPhase.STOPPING) {
      "The process application lifecycle has already entered shutdown. Start a fresh lifecycle or application context."
    }
    if (started) {
      return
    }

    val subscriptions = taskSubscriptionApiProvider.ifAvailable ?: return
    val registrationContext = TaskSubscriptionRegistrationContext(subscriptions)
    try {
      lifecycle.transitionTo(ProcessApplicationPhase.RUNNING, registrationContext)
    } catch (startupFailure: Exception) {
      try {
        lifecycle.transitionTo(ProcessApplicationPhase.STOPPED)
      } catch (rollbackFailure: Throwable) {
        if (rollbackFailure !== startupFailure) {
          startupFailure.addSuppressed(rollbackFailure)
        }
      }
      throw startupFailure
    }
    started = true
  }

  @Synchronized
  override fun stop() {
    if (!started) {
      return
    }

    try {
      lifecycle.transitionTo(ProcessApplicationPhase.STOPPED)
    } finally {
      started = false
    }
  }

  override fun stop(callback: Runnable) {
    try {
      stop()
    } finally {
      callback.run()
    }
  }

  override fun isRunning(): Boolean = started

  override fun isAutoStartup(): Boolean = true

  override fun getPhase(): Int = SPRING_LIFECYCLE_PHASE


}
