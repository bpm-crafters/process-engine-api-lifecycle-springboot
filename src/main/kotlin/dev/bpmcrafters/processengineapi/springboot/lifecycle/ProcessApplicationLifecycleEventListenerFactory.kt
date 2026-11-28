package dev.bpmcrafters.processengineapi.springboot.lifecycle

import org.springframework.context.ApplicationListener
import org.springframework.context.PayloadApplicationEvent
import org.springframework.context.event.ApplicationListenerMethodAdapter
import org.springframework.context.event.EventListener
import org.springframework.context.event.EventListenerFactory
import org.springframework.core.Ordered
import org.springframework.core.ResolvableType
import org.springframework.core.annotation.AnnotatedElementUtils
import java.lang.reflect.Method

/**
 * Keeps methods dedicated to lifecycle events on the lifecycle transition thread.
 * @since 2026.11.3
 */
internal class ProcessApplicationLifecycleEventListenerFactory : EventListenerFactory, Ordered {

  // Let specialized factories, such as Spring's transactional factory, handle their own listeners.
  override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE - 1

  override fun supportsMethod(method: Method): Boolean {
    val annotation = AnnotatedElementUtils.findMergedAnnotation(method, EventListener::class.java) ?: return false
    val eventClasses = annotation.classes
    if (eventClasses.isNotEmpty()) {
      return eventClasses.all { isLifecycleEvent(it.java) }
    }
    if (method.parameterCount == 0) {
      return false
    }

    val eventType = ResolvableType.forMethodParameter(method, 0)
    return isLifecycleEvent(eventType.resolve()) ||
      isLifecycleEvent(eventType.`as`(PayloadApplicationEvent::class.java).getGeneric(0).resolve())
  }

  override fun createApplicationListener(beanName: String, type: Class<*>, method: Method): ApplicationListener<*> =
    object : ApplicationListenerMethodAdapter(beanName, type, method) {
      override fun supportsAsyncExecution(): Boolean = false
    }

  private fun isLifecycleEvent(type: Class<*>?): Boolean =
    type != null && ProcessEngineApiLifecycleEvent::class.java.isAssignableFrom(type)
}
