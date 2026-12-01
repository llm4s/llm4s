package org.llm4s.spring

import org.llm4s.javaapi.{ JLlmClient, Llm4s }
import org.llm4s.javaapi.services.ChatMemoryStore
import org.slf4j.LoggerFactory
import org.springframework.aop.support.AopUtils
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
 * fully qualified name when another bean or alias already has that one (then that name with `#1`, `#2`, ...).
 *
 * A service whose type a bean of the application's own already has is left to that bean. Another `@AiService`'s bean
 * does not count, so a service that extends another is still built. A service at the top of such a hierarchy (one that
 * another extends and that extends none) gets a primary bean when the starter builds it, so injecting it by type is not
 * ambiguous; a service in the middle of a chain has to be injected by name. The application's own bean of such a
 * service is never changed: a warning asks it to mark the bean `@Primary` unless it already has. Only
 * a bean defined before this registrar runs is seen: one an auto-configuration ordered after it defines is a second
 * bean of the type. Spring 6.2's fallback beans would cover that, but the starter supports Spring 6.1.
 *
 * `@AiService` on a class or an annotation fails startup: only an interface can be built, and the annotation is read
 * where it is placed, not through a composed annotation.
 */
private[spring] class AiServicesRegistrar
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
      val services = AiServicesRegistrar.services(packages, environment, resourceLoader)
      services.foreach(register(_, services, registry))
    }
  }

  private def register(serviceType: Class[?], services: Seq[Class[?]], registry: BeanDefinitionRegistry): Unit = {
    // a service that extends this one is a second bean of this type, whoever builds it, so injecting this type would
    // be ambiguous: this type's own bean is made primary. Only at the top of a hierarchy: two primaries among the
    // candidates (a chain of three, each extended one primary) would make injecting the top type fail instead
    def other(that: Class[?]) = that ne serviceType
    val primary = services.exists(s => other(s) && serviceType.isAssignableFrom(s)) &&
      !services.exists(s => other(s) && s.isAssignableFrom(serviceType))
    // Spring hands an import registrar the context's ConfigurableListableBeanFactory; a parent context's bean counts too
    val ownBeans = BeanFactoryUtils
      .beanNamesForTypeIncludingAncestors(beanFactory.asInstanceOf[ListableBeanFactory], serviceType, true, false)
      .filterNot(name => AiServicesRegistrar.isService(registry, name))
    if (ownBeans.nonEmpty) {
      AiServicesRegistrar.logger.debug(
        "@AiService {}: the application defines its own bean ({}), so none is built",
        serviceType.getName,
        ownBeans.mkString(", ")
      )
      // the application's beans are its own: the starter never marks one primary, which could make two primaries of
      // another type the bean implements, but says so when the service that extends this type makes injecting it
      // by type ambiguous
      def markedPrimary(name: String) =
        registry.containsBeanDefinition(name) && registry.getBeanDefinition(name).isPrimary
      if (primary && !ownBeans.exists(markedPrimary))
        AiServicesRegistrar.logger.warn(
          "@AiService {} is extended by another @AiService, whose bean is also a {}: mark your own bean ({}) " +
            "@Primary to inject it by type, or inject it by name",
          serviceType.getName,
          serviceType.getSimpleName,
          ownBeans.mkString(", ")
        )
    } else {
      val definition = new RootBeanDefinition(classOf[AiServiceFactoryBean[?]])
      definition.setPrimary(primary)
      definition.getConstructorArgumentValues.addIndexedArgumentValue(0, serviceType)
      // lets the context match the bean by the service's type without building it first, at run time and under AOT
      definition.setAttribute(FactoryBean.OBJECT_TYPE_ATTRIBUTE, serviceType)
      definition.setTargetType(ResolvableType.forClassWithGenerics(classOf[AiServiceFactoryBean[?]], serviceType))
      registry.registerBeanDefinition(AiServicesRegistrar.freeName(serviceType, registry), definition)
    }
  }
}

private[spring] object AiServicesRegistrar {

  private val logger = LoggerFactory.getLogger(classOf[AiServicesRegistrar])

  /** Whether `name` is a bean this registrar defined: another `@AiService`, which does not stand in for this one. */
  private def isService(registry: BeanDefinitionRegistry, name: String): Boolean =
    registry.containsBeanDefinition(name) &&
      registry.getBeanDefinition(name).getBeanClassName == classOf[AiServiceFactoryBean[?]].getName

  /**
   * The interface's simple name, decapitalised; else, when a bean or an alias has that one (an unrelated bean, or
   * another package's service of the same simple name), its fully qualified name; else that name with `#1`, `#2`, ...
   * `isBeanNameInUse` counts a singleton registered with no definition too (`registerSingleton`: the application's, or
   * Spring's own, such as `environment`), which registering a definition under its name would replace.
   */
  private def freeName(serviceType: Class[?], registry: BeanDefinitionRegistry): String = {
    val qualified = serviceType.getName
    (Iterator(Introspector.decapitalize(serviceType.getSimpleName), qualified) ++
      Iterator.from(1).map(n => s"$qualified#$n"))
      .filterNot(registry.isBeanNameInUse)
      .next()
  }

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
final private[spring] class AiServiceFactoryBean[T](serviceType: Class[T])
    extends SmartFactoryBean[T]
    with BeanFactoryAware {

  private var beanFactory: BeanFactory = uninitialized

  override def setBeanFactory(beanFactory: BeanFactory): Unit = this.beanFactory = beanFactory

  override def getObjectType: Class[?] = serviceType

  override def isSingleton: Boolean = true

  override def isEagerInit: Boolean = true

  override def getObject: T = {
    val annotation = serviceType.getAnnotation(classOf[AiService])
    val tools = annotation.tools().toSeq.map { tool =>
      val bean = beanFactory.getBean(tool).asInstanceOf[AnyRef]
      // a CGLIB proxy's overriding methods carry no @Tool, so the builder would report none: say what is wrong instead
      if (AopUtils.isAopProxy(bean) && Llm4sTools.hasTools(AopUtils.getTargetClass(bean)))
        throw new IllegalStateException(Llm4sTools.proxied(s"tools bean ${tool.getName}"))
      bean
    }
    val withTools = Llm4s.aiService(serviceType).client(beanFactory.getBean(classOf[JLlmClient])).tools(tools*)
    val builder =
      if (annotation.memoryStore().isEmpty) withTools
      else withTools.memoryStore(beanFactory.getBean(annotation.memoryStore(), classOf[ChatMemoryStore]))
    builder.build()
  }
}
