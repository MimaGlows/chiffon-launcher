import java.util.Properties
import java.util.zip.ZipFile

plugins {
    java
    application
}

group = "dev.chiffon.launcher"
version = "0.1.0-SNAPSHOT"

repositories {
    mavenCentral()
    maven("https://libraries.minecraft.net")
    maven("https://jitpack.io")
}

val hmclPinnedCommit = "95fefc26d3038ed7e90b73b4f8def42c3c10a352"
val javafxVersion = "21.0.13.1"
val javafxClassifier: String = providers.gradleProperty("javafxClassifier").orNull ?: run {
    val os = System.getProperty("os.name").lowercase()
    val arch = System.getProperty("os.arch").lowercase()
    when {
        os.contains("win") -> "win"
        os.contains("mac") && (arch.contains("aarch64") || arch.contains("arm64")) -> "mac-aarch64"
        os.contains("mac") -> "mac"
        else -> throw GradleException(
            "Unsupported host OS/arch ($os / $arch) for MVP. Specify -PjavafxClassifier=win|mac|mac-aarch64."
        )
    }
}

val chiffonCoreProject = project(":chiffon-core")
val chiffonUpdaterRoot = chiffonCoreProject.projectDir.parentFile
val chiffonUpdaterProps = Properties().apply {
    val propsFile = chiffonUpdaterRoot.resolve("gradle.properties")
    require(propsFile.isFile) {
        "Expected upstream gradle.properties at ${propsFile.absolutePath}"
    }
    propsFile.inputStream().use { load(it) }
}
val chiffonCoreVersion = chiffonUpdaterProps.getProperty("project_version")
    ?.takeIf { it.isNotBlank() }
    ?: throw GradleException(
        "Missing 'project_version' in ${chiffonUpdaterRoot.resolve("gradle.properties").absolutePath}"
    )

project(":chiffon-core") {
    group = "dev.chiffonupdater"
    version = chiffonCoreVersion
    layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("chiffon-core"))

    repositories {
        mavenCentral()
    }

    plugins.withType<JavaPlugin>().configureEach {
        extensions.configure<JavaPluginExtension> {
            toolchain {
                languageVersion.set(JavaLanguageVersion.of(21))
            }
        }
        tasks.withType<JavaCompile>().configureEach {
            options.encoding = "UTF-8"
            options.release.set(21)
        }
        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
        }
    }
}

dependencies {
    implementation("org.jackhuang:HMCLCore:3.0")
    implementation(project(":chiffon-core"))

    // Runtime ships ONLY javafx-base with an explicit platform classifier.
    // javafx-graphics and javafx-controls are strictly excluded from final lib/.
    compileOnly("org.openjfx:javafx-base:$javafxVersion:$javafxClassifier")
    runtimeOnly("org.openjfx:javafx-base:$javafxVersion:$javafxClassifier")

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

application {
    mainClass.set("dev.chiffon.launcher.sidecar.SidecarMain")
    applicationName = "chiffon-sidecar"
    applicationDefaultJvmArgs = listOf("-Dhmcl.headless=true")
}

tasks.jar {
    archiveFileName.set("sidecar.jar")
    manifest {
        attributes(
            "Implementation-Title" to "Chiffon Launcher Sidecar",
            "Implementation-Version" to project.version.toString(),
            "Main-Class" to application.mainClass.get()
        )
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(21)
}

tasks.test {
    useJUnitPlatform()
}

val verifyHmclPatch = tasks.register("verifyHmclPatch") {
    group = "verification"
    description = "Verifies third_party/HMCL is at the pinned commit with all patches/hmcl/*.patch cleanly applied."

    val repoRoot = rootProject.projectDir.parentFile
    val submoduleDir = File(repoRoot, "third_party/HMCL")
    val patchDir = File(repoRoot, "patches/hmcl")

    doLast {
        if (!File(submoduleDir, ".git").exists()) {
            throw GradleException("HMCL submodule is not initialized at ${submoduleDir.absolutePath}")
        }

        fun runGit(vararg args: String): Pair<Int, String> {
            val process = ProcessBuilder(listOf("git", "-C", submoduleDir.absolutePath) + args)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText().trim()
            val code = process.waitFor()
            return code to output
        }

        val (headCode, headCommit) = runGit("rev-parse", "HEAD")
        if (headCode != 0 || headCommit != hmclPinnedCommit) {
            throw GradleException(
                "third_party/HMCL HEAD mismatch: expected $hmclPinnedCommit, got '$headCommit'"
            )
        }

        val patches = patchDir.listFiles { file -> file.isFile && file.name.endsWith(".patch") }
            ?.sortedBy { it.name }
            .orEmpty()
        if (patches.isEmpty()) {
            throw GradleException("No patch files found in ${patchDir.absolutePath}")
        }

        for (patch in patches) {
            val (revCode, revOut) = runGit("apply", "--reverse", "--check", patch.absolutePath)
            if (revCode != 0) {
                throw GradleException(
                    "HMCL patch '${patch.name}' is not cleanly applied to third_party/HMCL.\n" +
                        "Run scripts/hmcl-patch.ps1 --apply (or scripts/hmcl-patch.sh --apply).\n" +
                        "git output: $revOut"
                )
            }
            logger.lifecycle("[verifyHmclPatch] OK: ${patch.name} is cleanly applied at $hmclPinnedCommit")
        }
    }
}

val verifySidecarDist = tasks.register("verifySidecarDist") {
    group = "verification"
    description = "Asserts thin sidecar distribution invariants for javafx-base and embedded HMCLCore bootstrap jars."
    dependsOn(tasks.installDist)

    val distLibDir = layout.buildDirectory.dir("install/${application.applicationName}/lib")
    val expectedClassifier = javafxClassifier

    doLast {
        val libDir = distLibDir.get().asFile
        if (!libDir.isDirectory) {
            throw GradleException("Expected distribution lib directory does not exist: ${libDir.absolutePath}")
        }

        val jars = libDir.listFiles { f -> f.isFile && f.name.endsWith(".jar") }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()

        if (!jars.contains("sidecar.jar")) {
            throw GradleException("Expected sidecar.jar in ${libDir.absolutePath}, found: $jars")
        }

        val expectedJavafxBasePattern = Regex("^javafx-base-.*-${Regex.escape(expectedClassifier)}\\.jar$")
        val javafxBaseJars = jars.filter { expectedJavafxBasePattern.matches(it) }
        if (javafxBaseJars.size != 1) {
            throw GradleException(
                "Expected exactly one javafx-base jar with classifier '$expectedClassifier' in ${libDir.absolutePath}, found: $jars"
            )
        }

        val forbiddenJavafxJars = jars.filter {
            it.startsWith("javafx-graphics") || it.startsWith("javafx-controls") ||
                (it.startsWith("javafx-") && !expectedJavafxBasePattern.matches(it))
        }
        if (forbiddenJavafxJars.isNotEmpty()) {
            throw GradleException(
                "Forbidden JavaFX modules found in ${libDir.absolutePath}: $forbiddenJavafxJars"
            )
        }

        val chiffonCoreFile = libDir.listFiles { f ->
            f.isFile && (f.name == "chiffon-core.jar" || (f.name.startsWith("chiffon-core-") && f.name.endsWith(".jar")))
        }?.singleOrNull()
            ?: throw GradleException("Expected exactly one chiffon-core jar in ${libDir.absolutePath}, found: $jars")

        ZipFile(chiffonCoreFile).use { zip ->
            val coreEntry = "dev/chiffonupdater/core/ChiffonCore.class"
            if (zip.getEntry(coreEntry) == null) {
                throw GradleException(
                    "chiffon-core jar (${chiffonCoreFile.name}) is missing expected class entry: $coreEntry"
                )
            }
        }

        val hmclCoreFile = libDir.listFiles { f ->
            f.isFile && (f.name == "HMCLCore.jar" || (f.name.startsWith("HMCLCore-") && f.name.endsWith(".jar")))
        }?.singleOrNull()
            ?: throw GradleException("Expected exactly one HMCLCore jar in ${libDir.absolutePath}, found: $jars")

        val requiredEntries = listOf(
            "assets/game/HMCLTransformerDiscoveryService-1.0.jar",
            "assets/game/HMCLMultiMCBootstrap-1.0.jar"
        )
        ZipFile(hmclCoreFile).use { zip ->
            val missing = requiredEntries.filter { zip.getEntry(it) == null }
            if (missing.isNotEmpty()) {
                throw GradleException(
                    "HMCLCore jar (${hmclCoreFile.name}) is missing required embedded jars: $missing"
                )
            }
        }

        logger.lifecycle(
            "[verifySidecarDist] OK: sidecar.jar + ${jars.size - 1} libs, " +
                "chiffon-core=${chiffonCoreFile.name}, " +
                "javafx-base=${javafxBaseJars.single()}, no javafx-graphics/javafx-controls, " +
                "HMCLCore embedded jars verified (${requiredEntries.joinToString()})."
        )
    }
}

tasks.named("compileJava") {
    dependsOn(verifyHmclPatch)
}

tasks.named("check") {
    dependsOn(verifyHmclPatch, verifySidecarDist)
}
