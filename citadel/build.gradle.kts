plugins {
    kotlin("jvm") version "2.0.21"
    application
}

group = "by.citadel"
version = "1.0.0"

repositories {
    mavenCentral()
}

dependencies {
    // Все примитивы — из Bouncy Castle (проверенная реализация, без самописной математики шифров).
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

application {
    mainClass.set("citadel.CliKt")
    applicationName = "citadel"
    // Argon2id по умолчанию берёт 1 ГиБ памяти.
    applicationDefaultJvmArgs = listOf("-Xmx3g")
}

tasks.test {
    useJUnit()
    maxHeapSize = "2g"
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Один jar со всеми зависимостями: java -jar citadel.jar …
tasks.register<Jar>("fatJar") {
    archiveFileName.set("citadel.jar")
    manifest { attributes["Main-Class"] = "citadel.CliKt" }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    from({ configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) } }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/versions/**/module-info.class")
    }
}
