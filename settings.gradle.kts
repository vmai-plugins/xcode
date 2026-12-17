pluginManagement {
    includeBuild("build-logic")
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Hosted runners can hit shared Maven Central rate limits on metadata requests.
        if (System.getenv("GITHUB_ACTIONS") == "true") {
            exclusiveContent {
                forRepository { maven("https://maven-central.storage-download.googleapis.com/maven2/") }
                filter {
                    includeModule("org.jetbrains.kotlinx", "kotlinx-coroutines-play-services")
                    includeModule("org.jetbrains.kotlinx", "kotlinx-coroutines-bom")
                    includeGroup("org.bouncycastle")
                }
            }
        }
        mavenCentral()
    }
}

rootProject.name = "vmstudio-code"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

include(":app")

// Core layer — no feature module may be depended upon from here.
include(":core:common")
include(":core:ui")
include(":core:security")
include(":core:database")
include(":core:network")
include(":core:ssh")
include(":core:sftp")
include(":core:terminal")
include(":core:editor")
include(":core:git")
include(":core:project")
include(":core:connectors")
include(":core:ai")
include(":core:voice")
include(":core:update")

// Feature layer — flat; features never depend on each other.
include(":feature:projects")
include(":feature:servers")
include(":feature:files")
include(":feature:terminal")
include(":feature:editor")
include(":feature:ai")
include(":feature:tasks")
include(":feature:connectors")
include(":feature:settings")
include(":feature:browser")
include(":feature:diff")
