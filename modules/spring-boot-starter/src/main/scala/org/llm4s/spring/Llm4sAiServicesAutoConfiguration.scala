package org.llm4s.spring

import org.llm4s.javaapi.{ JLlmClient, Llm4s }
import org.llm4s.javaapi.services.ChatMemoryStore
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.{
  BeanFactory,
  BeanFactoryAware,
  BeanFactoryUtils,
  FactoryBean,
  ListableBeanFactory,
  SmartFactoryBean
}
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition
import org.springframework.beans.factory.support.{ BeanDefinitionRegistry, RootBeanDefinition }
import org.springframework.boot.autoconfigure.{ AutoConfiguration, AutoConfigurationPackages }
import org.springframework.boot.autoconfigure.condition.{ ConditionalOnClass, ConditionalOnProperty }
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.EnvironmentAware
import org.springframework.context.annotation.{
  ClassPathScanningCandidateComponentProvider,
  Import,
  ImportBeanDefinitionRegistrar
}
import org.springframework.context.ResourceLoaderAware
import org.springframework.core.env.Environment
import org.springframework.core.ResolvableType
import org.springframework.core.io.ResourceLoader
import org.springframework.core.`type`.AnnotationMetadata
import org.springframework.core.`type`.filter.AnnotationTypeFilter
import org.springframework.util.ClassUtils

import java.beans.Introspector
import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters.*

/**
 * Finds the application's `@AiService` interfaces and registers each as a bean (#2784), built with the context's
 * `JLlmClient`, so an AI service is injected like any other bean. Off with `llm4s.ai-services.enabled=false`, and with
 * the rest of the starter by `llm4s.enabled=false`.
 */
@AutoConfiguration(after = Array(classOf[Llm4sAutoConfiguration]))
@ConditionalOnClass(name = Array("org.llm4s.javaapi.Llm4s$"))
@ConditionalOnProperty(prefix = "llm4s", name = Array("enabled"), havingValue = "true", matchIfMissing = true)
@Import(Array(classOf[AiServicesRegistrar]))
class Llm4sAiServicesAutoConfiguration

/**
 * Scans `llm4s.ai-services.base-packages`, or the application's own packages (those `AutoConfigurationPackages` holds:
 * the `@SpringBootApplication` class's) when it is empty, for interfaces annotated `@AiService`, and registers an
 * [[AiServiceFactoryBean]] for each under the interface's simple name, decapitalised (`supportAssistant`), or its
 * fully qualified name when another bean already has that one. A service whose type a bean of the application's own
 * already has is left to that bean; another `@AiService`'s bean does not count, so a service that extends another is
 * still built. `@AiService` on a class or an annotation fails startup: only an interface can be built, and the
 * annotation is read where it is placed, not through a composed annotation.
 */
class AiServicesRegistrar
    extends ImportBeanDefinitionRegistrar
    with BeanFactoryAware
    with EnvironmentAware
    with ResourceLoaderAware {

  private var beanFactory: BeanFactory       = uninitialized
  private var environment: Environment       = uninitialized
  private var resourceLoader: ResourceLoader = uninitialized

  override def setBeanFactory(beanFactory: BeanFactory): Unit          = this.beanFactory = beanFactory
  override def setEnvironment(environment: Environment): Unit          = this.environment = environment
  override def setResourceLoader(resourceLoader: ResourceLoader): Unit = this.resourceLoader = resourceLoader

  override def registerBeanDefinitions(metadata: AnnotationMetadata, registry: BeanDefinitionRegistry): Unit = {
    val settings = Binder
      .get(environment)
      .bind("llm4s.ai-services", classOf[AiServicesProperties])
      .orElseGet(() => new AiServicesProperties)
    if (settings.enabled) {
      val packages = AiServicesRegistrar.packages(settings, beanFactory)
      AiServicesRegistrar.services(packages, environment, resourceLoader).foreach(register(_, registry))
    }
  }

  private def register(serviceType: Class[?], registry: BeanDefinitionRegistry): Unit = {
    // Spring hands an import registrar the context's ConfigurableListableBeanFactory; a parent context's bean counts too
    val ownBeans = BeanFactoryUtils
      .beanNamesForTypeIncludingAncestors(beanFactory.asInstanceOf[ListableBeanFactory], serviceType, true, false)
      .filterNot(name => AiServicesRegistrar.isService(registry, name))
    if (ownBeans.nonEmpty)
      AiServicesRegistrar.logger.debug(
        "@AiService {}: the application defines its own bean ({}), so none is built",
        serviceType.getName,
        ownBeans.mkString(", ")
      )
    else {
      val simple = Introspector.decapitalize(serviceType.getSimpleName)
      // a name another bean has already - an unrelated one, or another package's service of the same simple name
      val name       = if (registry.containsBeanDefinition(simple)) serviceType.getName else simple
      val definition = new RootBeanDefinition(classOf[AiServiceFactoryBean[?]])
      definition.getConstructorArgumentValues.addIndexedArgumentValue(0, serviceType)
      // lets the context match the bean by the service's type without building it first, at run time and under AOT
      definition.setAttribute(FactoryBean.OBJECT_TYPE_ATTRIBUTE, serviceType)
      definition.setTargetType(ResolvableType.forClassWithGenerics(classOf[AiServiceFactoryBean[?]], serviceType))
      registry.registerBeanDefinition(name, definition)
    }
  }
}

object AiServicesRegistrar {

  private val logger = LoggerFactory.getLogger(classOf[AiServicesRegistrar])

  /** Whether `name` is a bean this registrar defined: another `@AiService`, which does not stand in for this one. */
  private def isService(registry: BeanDefinitionRegistry, name: String): Boolean =
    registry.containsBeanDefinition(name) &&
      registry.getBeanDefinition(name).getBeanClassName == classOf[AiServiceFactoryBean[?]].getName

  /** `settings`' base packages, else the application's, else none (a context with no `@SpringBootApplication`). */
  private[spring] def packages(settings: AiServicesProperties, beanFactory: BeanFactory): Seq[String] =
    if (!settings.basePackages.isEmpty) settings.basePackages.asScala.toSeq
    else if (AutoConfigurationPackages.has(beanFactory)) AutoConfigurationPackages.get(beanFactory).asScala.toSeq
    else Seq.empty

  /** The `@AiService` types in `packages` and their subpackages, each once; a class among them is an error. */
  private[spring] def services(
    packages: Seq[String],
    environment: Environment,
    resourceLoader: ResourceLoader
  ): Seq[Class[?]] = {
    val scanner = new ClassPathScanningCandidateComponentProvider(false, environment) {
      // interfaces too: the default accepts only concrete classes
      override protected def isCandidateComponent(definition: AnnotatedBeanDefinition): Boolean =
        definition.getMetadata.isIndependent
    }
    scanner.setResourceLoader(resourceLoader)
    // the annotation itself, not one it annotates: a composed annotation would register its own type
    scanner.addIncludeFilter(new AnnotationTypeFilter(classOf[AiService], false))
    packages
      .flatMap(scanner.findCandidateComponents(_).asScala)
      .map(_.getBeanClassName)
      .distinct
      .map(ClassUtils.forName(_, resourceLoader.getClassLoader))
      .map { serviceType =>
        if (serviceType.isAnnotation)
          throw new IllegalStateException(
            s"@AiService is for interfaces, and ${serviceType.getName} is an annotation: a composed annotation is not " +
              "supported, so put @AiService on each interface"
          )
        if (!serviceType.isInterface)
          throw new IllegalStateException(
            s"@AiService is for interfaces, and ${serviceType.getName} is a class: annotate the interface it implements"
          )
        serviceType
      }
  }
}

/**
 * Builds one `@AiService` interface with `Llm4s.aiService`: the context's `JLlmClient`, the annotation's `tools` beans
 * and its `memoryStore` bean. Built when the context starts, not when first injected (`isEagerInit`), so a mistake in
 * the interface - a method `AiServiceBuilder.build()` refuses - or a missing tools or memory-store bean fails the
 * context's startup, with the builder's message naming the method.
 */
final class AiServiceFactoryBean[T](serviceType: Class[T]) extends SmartFactoryBean[T] with BeanFactoryAware {

  private var beanFactory: BeanFactory = uninitialized

  override def setBeanFactory(beanFactory: BeanFactory): Unit = this.beanFactory = beanFactory

  override def getObjectType: Class[?] = serviceType

  override def isSingleton: Boolean = true

  override def isEagerInit: Boolean = true

  override def getObject: T = {
    val annotation = serviceType.getAnnotation(classOf[AiService])
    val tools      = annotation.tools().toSeq.map(tool => beanFactory.getBean(tool).asInstanceOf[AnyRef])
    val withTools  = Llm4s.aiService(serviceType).client(beanFactory.getBean(classOf[JLlmClient])).tools(tools*)
    val builder =
      if (annotation.memoryStore().isEmpty) withTools
      else withTools.memoryStore(beanFactory.getBean(annotation.memoryStore(), classOf[ChatMemoryStore]))
    builder.build()
  }
}
