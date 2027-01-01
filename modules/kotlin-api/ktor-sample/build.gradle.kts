plugins {
    kotlin("jvm") version "2.0.21"
    application
}

val ktorVersion = "3.0.3"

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

application {
    mainClass.set("org.llm4s.kotlin.ktor.sample.ApplicationKt")
}

dependencies {
    implementation(project(":ktor"))
    implementation("io.ktor:ktor-server-netty:$ktorVersion")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
}

configurations.matching { it.isCanBeResolved }.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("org.llm4s:llm4s-kotlin-api")).using(project(":"))
    }
}

tasks.test {
    useJUnitPlatform()
}
