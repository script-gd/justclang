import org.gradle.api.tasks.bundling.ZipEntryCompression
import org.gradle.jvm.tasks.Jar

plugins {
    `java-library`
}

group = "org.scriptgd"
version = "0.1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.tukaani:xz:1.12")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
    withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 25
}

tasks.withType<Jar>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    manifest.attributes["Automatic-Module-Name"] = "org.scriptgd.justclang"
    from(files("LICENSE", "COPYING", "THIRD_PARTY_NOTICES.md")) {
        into("META-INF/justclang/licenses")
    }
}

val javaBaseJar by tasks.registering(Jar::class) {
    description = "Assembles the Java library and its in-process XZ decoder."
    group = "build"
    archiveClassifier = "java-base"
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    entryCompression = ZipEntryCompression.DEFLATED
    from(sourceSets.main.get().output)
    from({
        configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) }
    }) {
        exclude("META-INF/MANIFEST.MF", "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA")
        exclude("module-info.class", "META-INF/versions/**/module-info.class")
    }
    manifest.attributes["Multi-Release"] = "true"
}

val nativeRoot = providers.gradleProperty("nativeRoot").orElse("build/native")
val resourcesZip = providers.gradleProperty("resourcesZip").orElse("build/resources/resources-shared.zip")
val dictionary = providers.gradleProperty("xzDictionary").orElse("64MiB")
val packWorkers = providers.gradleProperty("packWorkers").orElse("2")
val python = providers.gradleProperty("python").orElse(
    if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "python" else "python3"
)
val fatJarPath = layout.buildDirectory.file("libs/justclang-${project.version}-all.jar")

tasks.register<Exec>("fatJar") {
    description = "Packs six native toolchains and shared target resources into one JAR."
    group = "build"
    dependsOn(javaBaseJar)
    inputs.file(javaBaseJar.flatMap { it.archiveFile })
    inputs.dir(nativeRoot.map { file(it) })
    inputs.file(resourcesZip.map { file(it) })
    inputs.dir("scripts")
    inputs.property("xzDictionary", dictionary)
    inputs.property("packWorkers", packWorkers)
    outputs.file(fatJarPath)
    outputs.file(fatJarPath.map { it.asFile.resolveSibling("${it.asFile.name}.summary.json") })
    outputs.file(fatJarPath.map { it.asFile.resolveSibling("${it.asFile.name}.sha256") })
    doFirst {
        commandLine(
            python.get(), "scripts/package.py",
            "--base-jar", javaBaseJar.get().archiveFile.get().asFile.absolutePath,
            "--native-root", file(nativeRoot.get()).absolutePath,
            "--resources", file(resourcesZip.get()).absolutePath,
            "--xz-dictionary", dictionary.get(),
            "--workers", packWorkers.get(),
            "--out", fatJarPath.get().asFile.absolutePath,
            "--replace"
        )
    }
}

val jdk25 = javaToolchains.launcherFor {
    languageVersion = JavaLanguageVersion.of(25)
}
val testSources = sourceSets.test.get()

tasks.test {
    failOnNoDiscoveredTests = false
}

val apiSmoke by tasks.registering(JavaExec::class) {
    description = "Checks target selection, request validation and compiler/linker argument construction."
    group = "verification"
    dependsOn(tasks.testClasses)
    mainClass = "org.scriptgd.justclang.ApiSmoke"
    javaLauncher = jdk25
    classpath = testSources.runtimeClasspath
}
tasks.check { dependsOn(apiSmoke) }

tasks.register<JavaExec>("nativeSmoke") {
    description = "Runs the integration checks against an explicitly supplied native library."
    group = "verification"
    dependsOn(tasks.testClasses)
    mainClass = "org.scriptgd.justclang.NativeSmoke"
    javaLauncher = jdk25
    classpath = testSources.runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    doFirst {
        val path = providers.gradleProperty("nativeLibrary").orNull
            ?: throw GradleException("Pass -PnativeLibrary=<path to the JustClang shared library>")
        args(file(path).absolutePath)
    }
}

tasks.register<JavaExec>("packageSmoke") {
    description = "Runs integration checks with the assembled JAR as the library on the classpath."
    group = "verification"
    dependsOn(tasks.testClasses)
    mainClass = "org.scriptgd.justclang.NativeSmoke"
    javaLauncher = jdk25
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val selectedJar = providers.gradleProperty("distributionJar")
    classpath = testSources.output + files(selectedJar.map { file(it) })
    doFirst {
        if (!selectedJar.isPresent) {
            throw GradleException("Pass -PdistributionJar=<path to the fat or single-host JAR>")
        }
    }
}
