import java.security.MessageDigest

plugins {
    kotlin("jvm") version "2.0.21"
    application
}

group = "by.citadel"
// В CI номер версии растёт с каждой сборкой: 1.0.N
version = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")

repositories {
    mavenCentral()
}

dependencies {
    // Все примитивы — из Bouncy Castle (проверенная реализация, без самописной математики шифров).
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

// Примеры из архива собираются вместе с библиотекой — значит, они точно рабочие.
sourceSets {
    create("examples") {
        kotlin.srcDir("examples/kotlin")
        java.srcDir("examples/java")
        compileClasspath += sourceSets.main.get().output + configurations.runtimeClasspath.get()
        runtimeClasspath += output + compileClasspath
    }
}

tasks.named("check") {
    dependsOn("compileExamplesKotlin", "compileExamplesJava")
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

// Воспроизводимая сборка: одинаковые исходники → побайтно одинаковые jar и zip на любой машине
// (без меток времени, в одном порядке, с одинаковыми правами файлов).
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    dirPermissions { unix("rwxr-xr-x") }
    filePermissions { unix("rw-r--r--") }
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

// Лёгкий jar — только сама Цитадель (нужны kotlin-stdlib и bcprov-jdk18on).
tasks.jar {
    archiveFileName.set("citadel-lib.jar")
}

// Всё в одном архиве: программа, библиотека, запуск, инструкция, примеры, контрольные суммы.
val bundleDir = layout.buildDirectory.dir("bundle/citadel")

val prepareBundle = tasks.register<Copy>("prepareBundle") {
    dependsOn("fatJar", "jar")
    into(bundleDir)
    from(layout.buildDirectory.file("libs/citadel.jar"))
    from(layout.buildDirectory.file("libs/citadel-lib.jar")) { into("lib") }
    from("dist")
    from("README.md", "SPEC.md")
    from("examples") { into("examples") }
    from("formal") { into("formal") }
    doLast {
        val dir = bundleDir.get().asFile
        val files = dir.walkTopDown().filter { it.isFile && it.name != "SHA256SUMS.txt" }.sortedBy { it.path }
        val sums = files.joinToString("") { f ->
            val md = MessageDigest.getInstance("SHA-256")
            val hex = md.digest(f.readBytes()).joinToString("") { "%02x".format(it) }
            "$hex  ${f.relativeTo(dir).invariantSeparatorsPath}\n"
        }
        File(dir, "SHA256SUMS.txt").writeText(sums)
        File(dir, "VERSION.txt").writeText("Цитадель ${project.version}\n")
    }
}

tasks.register<Zip>("bundle") {
    dependsOn(prepareBundle)
    archiveFileName.set("citadel.zip")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    from(layout.buildDirectory.dir("bundle")) { exclude("citadel/citadel", "citadel/citadel.bat") }
    // Скрипты запуска — исполняемые (права задаются явно, а не берутся с диска).
    from(layout.buildDirectory.dir("bundle")) {
        include("citadel/citadel", "citadel/citadel.bat")
        filePermissions { unix("rwxr-xr-x") }
    }
}
