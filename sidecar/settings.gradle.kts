rootProject.name = "chiffon-sidecar"

@Suppress("UnstableApiUsage")
includeBuild("../third_party/HMCL") {
    dependencySubstitution {
        substitute(module("org.jackhuang:HMCLCore")).using(project(":HMCLCore"))
    }
}

// Direct subproject mount for Chiffon Updater `:core` (`dev.chiffonupdater:chiffon-core`).
// Defaults to the pinned submodule `../third_party/chiffon-updater`; override locally via
// `-PchiffonUpdaterDir=../chiffon-updater` or `CHIFFON_UPDATER_DIR` during co-development.
// Mounting only `:core` bypasses upstream Stonecutter / Fabric Loom / NeoGradle toolchains
// so pure JDK 21 + Gradle 9.9.3 builds stay clean and hermetic.
val chiffonUpdaterDirPath = providers.gradleProperty("chiffonUpdaterDir")
    .orElse(providers.environmentVariable("CHIFFON_UPDATER_DIR"))
    .orNull
    ?.takeIf { it.isNotBlank() }

val chiffonUpdaterDir = if (chiffonUpdaterDirPath != null) {
    file(chiffonUpdaterDirPath)
} else {
    file("../third_party/chiffon-updater")
}

val chiffonCoreDir = chiffonUpdaterDir.resolve("core")
require(chiffonCoreDir.isDirectory) {
    "Expected Chiffon Updater :core directory at ${chiffonCoreDir.absolutePath}. " +
        "Initialize submodule `third_party/chiffon-updater` or set -PchiffonUpdaterDir / CHIFFON_UPDATER_DIR."
}

include(":chiffon-core")
project(":chiffon-core").projectDir = chiffonCoreDir
