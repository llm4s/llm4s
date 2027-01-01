plugins {
    kotlin("jvm") version "2.0.21"
    `java-library`
    jacoco
    `maven-publish`
    signing
    id("org.jetbrains.dokka") version "2.0.0"
}

val llm4sVersion: String = providers.gradleProperty("llm4sVersion").getOrElse("0.1.0-SNAPSHOT")
// Ktor 3.0.3 targets Kotlin 2.0.21 and kotlinx-coroutines 1.9.0, matching the root llm4s-kotlin-api build.
val ktorVersion = "3.0.3"

group = "org.llm4s"
version = llm4sVersion

repositories {
    mavenLocal()
    mavenCentral()
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}
tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
}

dependencies {
    // Declared as a module coordinate rather than `project(":")` because Kotlin 2.0.21's PomDependenciesRewriter calls
    // ProjectDependency.getDependencyProject(), which Gradle 9 removed. Resolved configurations substitute the root project
    // below so local builds and tests always use the in-tree sources before publishing.
    api("org.llm4s:llm4s-kotlin-api:$llm4sVersion")
    api("io.ktor:ktor-server-core:$ktorVersion")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("io.mockk:mockk:1.13.16")
    testImplementation("io.mockk:mockk-agent-jvm:1.13.16")
}

configurations.matching { it.isCanBeResolved }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("org.llm4s:llm4s-kotlin-api")).using(project(":"))
    }
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("-Djdk.attach.allowAttachSelf=true")
    finalizedBy(tasks.jacocoTestReport)
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required = true
        html.required = true
    }
}

tasks.jacocoTestCoverageVerification {
    violationRules {
        rule {
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = "1.00".toBigDecimal()
            }
        }
    }
}

tasks.check {
    dependsOn(tasks.jacocoTestCoverageVerification)
}

// ---- publishing: org.llm4s:llm4s-ktor on Maven Central ----

dokka {
    moduleName.set("llm4s-ktor")
}

java {
    withSourcesJar()
}

val dokkaJavadocJar = tasks.register<Jar>("dokkaJavadocJar") {
    description = "A javadoc jar holding the Dokka HTML of the KDoc, as Maven Central requires"
    group = "documentation"
    archiveClassifier.set("javadoc")
    from(tasks.named("dokkaGeneratePublicationHtml"))
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "llm4s-ktor"
            from(components["java"])
            artifact(dokkaJavadocJar)
            // The same project metadata as every sbt-published llm4s artifact (build.sbt, `inThisBuild`);
            // scripts/check-kotlin-publication.sh fails when the two disagree.
            pom {
                name.set("llm4s-ktor")
                description.set(
                    "Ktor server plugin for LLM4S Kotlin API: install(Llm4s) lifecycle management and SSE agent streaming."
                )
                url.set("https://llm4s.org")
                properties.put("info.versionScheme", "early-semver")
                licenses {
                    license {
                        name.set("MIT")
                        url.set("https://mit-license.org/")
                        distribution.set("repo")
                    }
                }
                organization {
                    name.set("llm4s")
                    url.set("https://github.com/llm4s/")
                }
                scm {
                    url.set("https://github.com/llm4s/llm4s")
                    connection.set("scm:git:https://github.com/llm4s/llm4s.git")
                }
                developers {
                    developer {
                        id.set("rorygraves")
                        name.set("Rory Graves")
                        url.set("https://github.com/rorygraves")
                        email.set("rory.graves@fieldmark.co.uk")
                    }
                }
            }
        }
    }
    repositories {
        maven {
            name = "staging"
            url = uri(rootProject.layout.buildDirectory.dir("staging-deploy"))
        }
    }
}

val signingKey: String? = providers.gradleProperty("signingKey").orNull
signing {
    isRequired = signingKey != null
    if (signingKey != null) {
        useInMemoryPgpKeys(signingKey, providers.gradleProperty("signingPassword").orNull)
        sign(publishing.publications["maven"])
    }
}
