package com.phoslit.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Release pipeline drift gate. The in-app updater is a contract with CI: if a
 * workflow refactor renames an asset, a version.json key, or the FileProvider
 * cache path — or a gradle refactor drops a BuildConfig field — self-updates
 * silently brick for every installed device. These gates pin BOTH sides of
 * every contract line in one test so a rename fails JVM CI, not a phone.
 */
class ReleasePipelineGateTest {

    private fun root(path: String): String = File("../$path").readText().replace("\r\n", "\n")

    private val workflow = root(".github/workflows/build-head.yml")
    private val gradle = root("app/build.gradle.kts")
    private val gitignore = root(".gitignore")
    private val updaterSrc = src("src/main/java/com/phoslit/app/updater/GitHubUpdater.kt")
    private val manifest = src("src/main/AndroidManifest.xml")
    private val filePaths = src("src/main/res/xml/file_paths.xml")

    private fun src(path: String): String = File(path).readText().replace("\r\n", "\n")

    @Test
    fun workflowProducesExactlyWhatTheUpdaterConsumes() {
        // Asset names must match the updater constants verbatim.
        assertTrue("workflow must publish the exact APK asset name",
            workflow.contains("phosLit-latest.apk") &&
                updaterSrc.contains("\"phosLit-latest.apk\""))
        assertTrue("workflow must publish the exact manifest asset name",
            workflow.contains("version.json") &&
                updaterSrc.contains("\"version.json\""))
        // Every version.json key the updater parses must be emitted by jq.
        for (key in listOf("sha", "shortSha", "versionCode", "commitMessage")) {
            assertTrue("workflow drops version.json key '$key' the updater reads",
                workflow.contains(key))
            assertTrue("updater no longer parses '$key'", updaterSrc.contains("\"$key\""))
        }
        // Rolling pre-release target must stay what the updater queries.
        assertTrue("workflow keeps the rolling tag", workflow.contains("tag_name: latest"))
        assertTrue("workflow keeps publishing to a pre-release",
            workflow.contains("prerelease: true"))
    }

    @Test
    fun workflowWiringStaysComplete() {
        assertTrue("push-to-main trigger", workflow.contains("push:"))
        assertTrue("manual trigger", workflow.contains("workflow_dispatch:"))
        assertTrue("release write perms", workflow.contains("contents: write"))
        for (secret in listOf(
            "secrets.KEYSTORE_BASE64", "secrets.KEYSTORE_PASSWORD",
            "secrets.KEY_ALIAS", "secrets.KEY_PASSWORD", "secrets.UPDATER_GITHUB_PAT"
        )) {
            assertTrue("secret wiring missing: $secret", workflow.contains(secret))
        }
        assertTrue("versionCode sourced from run number",
            workflow.contains("CI_VERSION_CODE: \${{ github.run_number }}"))
        assertTrue("commit sha sourced from push", workflow.contains("GIT_SHA: \${{ github.sha }}"))
        assertTrue("keystore decode is optional (unsigned fallback stays green)",
            workflow.contains("if [ -n \"\$KEYSTORE_BASE64\" ]"))
        assertTrue("release build task", workflow.contains("./gradlew assembleRelease"))
    }

    @Test
    fun gradleBuildConfigContractStaysExposed() {
        assertTrue("buildConfig generation on", gradle.contains("buildConfig = true"))
        assertTrue("CI-driven versionCode", gradle.contains("versionCode = ciVersionCode"))
        for (field in listOf("GIT_SHA", "GITHUB_OWNER", "GITHUB_REPO", "GITHUB_PAT")) {
            assertTrue("BuildConfig field dropped: $field",
                gradle.contains("buildConfigField(\"String\", \"$field\""))
        }
        assertTrue("release signing config exists", gradle.contains("signingConfigs"))
        assertTrue("release build selects release keystore when provided",
            gradle.contains("signingConfigs.getByName(\"release\")"))
        assertTrue("unsigned/CI-keyless builds fall back to debug signing",
            gradle.contains("signingConfigs.getByName(\"debug\")"))
        assertTrue("applicationId matches FileProvider authority pattern",
            gradle.contains("applicationId = \"com.phoslit.app\"") &&
                manifest.contains("\${applicationId}.fileprovider"))
    }

    @Test
    fun installChainFilePlumbingMatchesUpdaterPaths() {
        // cacheDir/updates <- FileProvider <cache-path path="updates/">.
        assertTrue("updater stages APK under cacheDir/updates",
            updaterSrc.contains("File(context.cacheDir, \"updates\")"))
        assertTrue("file_paths.xml exposes the same directory",
            filePaths.contains("path=\"updates/\""))
        assertTrue("provider authority is applicationId-scoped",
            manifest.contains("android:authorities=\"\${applicationId}.fileprovider\""))
        assertTrue("installer capability is gated",
            updaterSrc.contains("canRequestPackageInstalls()"))
    }

    @Test
    fun secretsAndArtifactsStayOutOfGit() {
        assertTrue(gitignore.contains("*.jks"))
        assertTrue(gitignore.contains("*.keystore"))
        assertTrue(gitignore.contains("tools/*.exe"))
        assertTrue(gitignore.contains("app/build/"))
        assertTrue(gitignore.contains("phosLit-latest.apk"))
        assertTrue(gitignore.contains("version.json"))
    }
}
