package digital.vmstudio.code.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubBuildDetectionTest {
    @Test
    fun `an Android declaration in a nested module identifies an app`() {
        val paths = setOf("mobile/app/build.gradle.kts")
        assertEquals(RepositoryBuildKind.ANDROID_APP, repositoryBuildKind(
            paths, listOf("""plugins { id("com.android.application") }"""), emptyList(),
        ))
    }

    @Test
    fun `an Android root declaration without applying it does not make an app`() {
        val paths = setOf("build.gradle.kts", "library/build.gradle.kts")
        val scripts = listOf("""alias(libs.plugins.android.application) apply false""", """id("com.android.library")""")
        assertEquals(RepositoryBuildKind.ANDROID_LIBRARY, repositoryBuildKind(paths, scripts, emptyList()))
    }

    @Test
    fun `a WordPress plugin has a plugin header`() {
        assertEquals(RepositoryBuildKind.WORDPRESS_PLUGIN, repositoryBuildKind(
            setOf("plugin.php"), emptyList(), listOf("<?php\n/*\nPlugin Name: Test Plugin\n*/"),
        ))
    }

    @Test
    fun `only a manual workflow with an APK build qualifies`() {
        assertTrue(supportsManualApkBuild("on:\n  workflow_dispatch:\njobs:\n  build:\n    run: ./gradlew :app:assembleDebug"))
        assertTrue(supportsManualApkBuild("on: [push, workflow_dispatch]\njobs:\n  build:\n    run: ./gradlew assembleDebug"))
        assertFalse(supportsManualApkBuild("on: [push]\njobs:\n  build:\n    run: ./gradlew assembleDebug"))
        assertFalse(supportsManualApkBuild("on: [workflow_dispatch]\njobs:\n  build:\n    run: ./gradlew lintDebug"))
    }

    @Test
    fun `only advertised manual build variants can be selected`() {
        val workflow = """
            on:
              workflow_dispatch:
                inputs:
                  variant:
                    type: choice
                    default: release
                    options:
                      - debug
                      - release
            jobs:
              assemble:
                steps:
                  - run: ./gradlew assembleDebug
        """.trimIndent()
        assertEquals(
            ApkBuildVariantInput("variant", listOf("debug", "release"), "release"),
            apkBuildVariantInput(workflow),
        )
        assertEquals(null, apkBuildVariantInput(workflow.replace("workflow_dispatch:", "workflow_call:")))
    }
}
