package digital.vmstudio.code.core.git

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubActionsTest {
    @Test fun flutterApkUsesNestedGradleWithoutTrackedWrapper() {
        val files = listOf("pubspec.yaml", "lib/main.dart", "android/app/build.gradle.kts",
            "android/app/src/main/AndroidManifest.xml", ".github/workflows/build_x_agents.yml")
        assertEquals(AndroidProjectKind.FLUTTER, androidProjectKind(files))
        assertTrue(supportsAndroidBuild(files))
        assertEquals(AndroidProjectKind.NONE, androidProjectKind(files - "lib/main.dart"))
        assertEquals(AndroidProjectKind.NONE, androidProjectKind(listOf("plugin.php", "readme.txt")))
        assertEquals(AndroidProjectKind.ROOT_GRADLE, androidProjectKind(
            listOf("settings.gradle", "gradlew", "app/src/main/AndroidManifest.xml")))
    }

    @Test fun customWorkflowRequiresManualApkBuildAndNoRequiredInputs() {
        val source = """
            name: Build & Release X-Agents Mobile
            on:
              push:
                branches: [ main ]
              workflow_dispatch:
            jobs:
              build-apk:
                steps:
                  - run: flutter build apk --release
                  - uses: actions/upload-artifact@v4
                    with:
                      path: build/app/outputs/flutter-apk/app-release.apk
        """.trimIndent()
        assertTrue(isApkWorkflow(source))
        assertEquals(false, isApkWorkflow(source.replace("workflow_dispatch:", "pull_request:")))
        assertEquals(false, isApkWorkflow(source.replace("flutter build apk", "flutter build appbundle")))
        assertEquals(false, isApkWorkflow(source.replace("flutter build apk", "flutter analyze")))
        assertEquals(false, isApkWorkflow(source.replace("workflow_dispatch:", "workflow_dispatch: { inputs: { key: { required: true } } }")))
    }

    @Test fun androidBuildNeedsManifestAndManualApkWorkflow() {
        val gradle = listOf("gradlew", "build.gradle.kts")
        assertEquals(false, supportsAndroidBuild(gradle))
        assertTrue(supportsAndroidBuild(gradle + "app/src/main/AndroidManifest.xml"))
        val jobs = "\njobs:\n  build:\n    steps:\n      - run: ./gradlew assembleDebug\n      - path: app/*.apk"
        assertTrue(isApkWorkflow("on: [push, workflow_dispatch]" + jobs))
        assertEquals(false, isApkWorkflow("on: push" + jobs))
        assertEquals(false, isApkWorkflow("on:\n  workflow_dispatch:\n    inputs:\n      key:\n        required: true" + jobs))
        assertEquals(false, isApkWorkflow("on: workflow_dispatch\njobs:\n  lint: {}"))
    }

    @Test
    fun workflowDataModelVerification() {
        val workflow = GitHubWorkflow(
            id = 161335L,
            name = "Android CI / CD Build",
            path = ".github/workflows/android.yml",
            state = "active",
            badgeUrl = "https://github.com/vmai-plugins/xcode/workflows/CI%20Build/badge.svg",
        )

        assertEquals(161335L, workflow.id)
        assertEquals("Android CI / CD Build", workflow.name)
        assertEquals(".github/workflows/android.yml", workflow.path)
        assertEquals("active", workflow.state)
        assertNotNull(workflow.badgeUrl)
    }

    @Test
    fun workflowRunDataModelVerification() {
        val run = GitHubWorkflowRun(
            id = 30433642L,
            name = "Assemble APK",
            displayTitle = "ci: add GitHub Actions Android CI/CD pipeline",
            headBranch = "main",
            status = "completed",
            conclusion = "success",
            runNumber = 42,
            event = "push",
            htmlUrl = "https://github.com/vmai-plugins/xcode/actions/runs/30433642",
            createdAt = "2026-11-13T14:40:00Z",
            updatedAt = "2026-11-13T14:45:00Z",
        )

        assertEquals(30433642L, run.id)
        assertEquals("completed", run.status)
        assertEquals("success", run.conclusion)
        assertEquals(42, run.runNumber)
        assertEquals("ci: add GitHub Actions Android CI/CD pipeline", run.displayTitle)
        assertEquals("main", run.headBranch)
    }

    @Test
    fun logTruncationRetainsLatestRelevantLogs() {
        val lines = (1..200).map { "Log line $it" }
        val truncated = if (lines.size > 150) {
            "... (${lines.size - 150} earlier log lines omitted) ...\n" + lines.takeLast(150).joinToString("\n")
        } else {
            lines.joinToString("\n")
        }

        assertTrue(truncated.contains("Log line 200"))
        assertTrue(truncated.contains("50 earlier log lines omitted"))
    }
}
