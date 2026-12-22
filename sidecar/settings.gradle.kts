rootProject.name = "chiffon-sidecar"

@Suppress("UnstableApiUsage")
includeBuild("../third_party/HMCL") {
    dependencySubstitution {
        substitute(module("org.jackhuang:HMCLCore")).using(project(":HMCLCore"))
    }
}

// Reserved integration slot for Chiffon Updater `:core` (`dev.chiffonupdater:chiffon-core`).
// Never hardcode external local paths; pass `-PchiffonUpdaterDir=../chiffon-updater`
// or set `CHIFFON_UPDATER_DIR` during local co-development.
val chiffonUpdaterDirPath = providers.gradleProperty("chiffonUpdaterDir")
    .orElse(providers.environmentVariable("CHIFFON_UPDATER_DIR"))
    .orNull
if (!chiffonUpdaterDirPath.isNullOrBlank()) {
    val chiffonUpdaterDir = file(chiffonUpdaterDirPath)
    require(chiffonUpdaterDir.isDirectory) {
        "Configured chiffonUpdaterDir does not exist: ${chiffonUpdaterDir.absolutePath}"
    }
    @Suppress("UnstableApiUsage")
    includeBuild(chiffonUpdaterDir) {
        dependencySubstitution {
            substitute(module("dev.chiffonupdater:chiffon-core")).using(project(":core"))
        }
    }
}
