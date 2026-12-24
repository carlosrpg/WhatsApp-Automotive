// On a PC dependencies come from a private Maven mirror, never straight from an upstream registry. Put its
// address and a short-lived token in ~/.gradle/gradle.properties:
//   mirrorUrl=…  mirrorUser=…  mirrorToken=…
// Without them only an --offline build runs, from what the Gradle cache already holds; the upstream
// addresses below are then just the names the cached files are filed under. GitHub's own runner, which
// has no such cache, takes them from those addresses.
pluginManagement {
    val mirror = providers.gradleProperty("mirrorUrl").orNull
    require(mirror != null || gradle.startParameter.isOffline || providers.environmentVariable("GITHUB_ACTIONS").isPresent) {
        "Set mirrorUrl in ~/.gradle/gradle.properties (see settings.gradle.kts), or build with --offline."
    }
    repositories {
        if (mirror != null) maven(mirror) {
            credentials {
                username = providers.gradleProperty("mirrorUser").orNull
                password = providers.gradleProperty("mirrorToken").orNull
            }
        } else {
            google()
            mavenCentral()
            gradlePluginPortal()
        }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        val mirror = providers.gradleProperty("mirrorUrl").orNull
        if (mirror != null) maven(mirror) {
            credentials {
                username = providers.gradleProperty("mirrorUser").orNull
                password = providers.gradleProperty("mirrorToken").orNull
            }
        } else {
            google()
            mavenCentral()
            maven("https://maven.mozilla.org/maven2/") { content { includeGroupByRegex("org\\.mozilla.*") } }
        }
    }
}

rootProject.name = "WhatsApp-Automotive"
include(":app")
