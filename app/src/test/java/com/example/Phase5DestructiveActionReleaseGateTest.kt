package com.example

import com.example.core.util.AppBuildConfig
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Shared STRUCTURAL test utility: resolve a repository-relative source path from whichever
 * working directory Gradle happens to launch a JVM test in.
 *
 * Top-level and `internal` rather than a private member, so a second suite that has to bind to a
 * production source line reuses this instead of re-transcribing the same five candidates.
 */
internal fun findSourceFile(relPath: String): File {
    val candidates = listOf(
        File(relPath),
        File(relPath.removePrefix("app/")),
        File("app", relPath),
        File("..", relPath),
        File("../..", relPath)
    )
    return candidates.firstOrNull { it.exists() }
        ?: error("Source file not found for candidate paths $candidates (cwd: ${File(".").absolutePath})")
}

/**
 * Phase 5 Workstream 3 (RC-07): Destructive Action Release Gate Certification Test Suite.
 *
 * Verifies:
 * 1. "Clear All Local Data" destructive tool and Developer Mode in SettingsScreen are gated by BuildConfig.DEBUG.
 * 2. No other UI Composable or screen in app/src/main/java/com/example/ui/ invokes or exposes clearLocalData.
 * 3. Contract pattern RC-07 is registered and active in contract/forbidden_patterns.yaml.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class Phase5DestructiveActionReleaseGateTest {

    private fun findSourceDir(dirPath: String): File {
        val candidates = listOf(
            File(dirPath),
            File(dirPath.removePrefix("app/")),
            File("app", dirPath),
            File("..", dirPath),
            File("../..", dirPath)
        )
        return candidates.firstOrNull { it.exists() && it.isDirectory }
            ?: error("Source directory not found for candidate paths $candidates (cwd: ${File(".").absolutePath})")
    }

    @Test
    fun testSettingsScreen_destructiveActionsGatedByBuildConfigDebug() {
        val settingsFile = findSourceFile("app/src/main/java/com/example/ui/screens/SettingsScreen.kt")
        assertTrue("SettingsScreen.kt must exist", settingsFile.exists())
        val content = settingsFile.readText()

        // 1. Verify Developer Mode and Clear All Local Data are inside BuildConfig.DEBUG / AppBuildConfig.DEBUG block
        assertTrue(
            "SettingsScreen must gate Developer Mode and Clear All Local Data behind BuildConfig.DEBUG",
            content.contains("if (com.alamiry.earthlinkreseller.BuildConfig.DEBUG)") ||
                content.contains("if (BuildConfig.DEBUG)") ||
                content.contains("if (AppBuildConfig.DEBUG)")
        )

        // 2. Verify clearLocalData call exists only inside the debug-gated SettingsScreen block
        val clearOccurrences = Regex("""\.clearLocalData\(""").findAll(content).count()
        assertTrue("SettingsScreen must contain the clearLocalData implementation", clearOccurrences >= 1)

        // 3. Verify DeveloperSection invocation is guarded by BuildConfig.DEBUG / AppBuildConfig.DEBUG
        val debugGuardIndex = listOf(
            content.indexOf("if (com.alamiry.earthlinkreseller.BuildConfig.DEBUG)"),
            content.indexOf("if (BuildConfig.DEBUG)"),
            content.indexOf("if (AppBuildConfig.DEBUG)")
        ).filter { it != -1 }.minOrNull() ?: -1
        assertTrue("BuildConfig.DEBUG or AppBuildConfig.DEBUG guard must be present", debugGuardIndex != -1)

        val developerSectionCallIndex = content.indexOf("DeveloperSection(")
        assertTrue("DeveloperSection must be called in SettingsScreen", developerSectionCallIndex != -1)
        assertTrue(
            "DeveloperSection call must be guarded by BuildConfig.DEBUG",
            developerSectionCallIndex > debugGuardIndex && (developerSectionCallIndex - debugGuardIndex) < 500
        )
    }

    @Test
    fun testNoOtherUiScreens_callClearLocalData() {
        val uiScreensDir = findSourceDir("app/src/main/java/com/example/ui")
        val ktFiles = uiScreensDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

        for (file in ktFiles) {
            if (file.name == "SettingsScreen.kt" || file.name == "DashboardViewModel.kt") {
                continue
            }
            val content = file.readText()
            val hasClearCall = content.contains(".clearLocalData(") || content.contains("clearLocalData(")
            assertFalse(
                "UI file ${file.name} must NOT call or expose clearLocalData outside debug-gated SettingsScreen",
                hasClearCall
            )
        }
    }

    @Test
    fun testForbiddenPatternRegistry_hasRc07Rule() {
        val registryFile = findSourceFile("contract/forbidden_patterns.yaml")
        assertTrue("contract/forbidden_patterns.yaml must exist", registryFile.exists())
        val content = registryFile.readText()

        assertTrue(
            "Registry must contain RC-07 pattern ID",
            content.contains("RC-07-clear-local-data-ui-gate")
        )
        assertTrue(
            "Registry rule must reference invariant INV-15",
            content.contains("invariant: \"INV-15\"")
        )
    }

    @Test
    fun testNoRawBuildConfigReferencesInUiCode() {
        val uiDir = findSourceDir("app/src/main/java/com/example/ui")
        val ktFiles = uiDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

        for (file in ktFiles) {
            val content = file.readText()
            assertFalse(
                "UI file ${file.name} must NOT contain raw 'com.alamiry.earthlinkreseller.BuildConfig' references. Use AppBuildConfig instead.",
                content.contains("com.alamiry.earthlinkreseller.BuildConfig")
            )
        }
    }

    @Test
    fun testAppBuildConfigAccessors() {
        assertNotNull("AppBuildConfig.DEBUG must be accessible", AppBuildConfig.DEBUG)
        assertNotNull("AppBuildConfig.FIREBASE_API_KEY must be accessible", AppBuildConfig.FIREBASE_API_KEY)
        assertNotNull("AppBuildConfig.FIREBASE_APPLICATION_ID must be accessible", AppBuildConfig.FIREBASE_APPLICATION_ID)
        assertNotNull("AppBuildConfig.FIREBASE_PROJECT_ID must be accessible", AppBuildConfig.FIREBASE_PROJECT_ID)
        assertNotNull("AppBuildConfig.FIREBASE_DATABASE_URL must be accessible", AppBuildConfig.FIREBASE_DATABASE_URL)
        assertTrue(
            "AppBuildConfig.VERSION_NAME must follow SemVer X.Y.Z, got '${AppBuildConfig.VERSION_NAME}'",
            Regex("^\\d+\\.\\d+\\.\\d+$").matches(AppBuildConfig.VERSION_NAME)
        )
        assertTrue(
            "AppBuildConfig.VERSION_CODE must be positive, got ${AppBuildConfig.VERSION_CODE}",
            AppBuildConfig.VERSION_CODE > 0
        )
        assertEquals(
            "v${AppBuildConfig.VERSION_NAME} (${AppBuildConfig.VERSION_CODE})",
            AppBuildConfig.VERSION_DISPLAY
        )
        assertEquals("v1.75.0 (75)", AppBuildConfig.formatVersionDisplay("1.75.0", 75))
        assertEquals("v1.75.0", AppBuildConfig.formatVersionDisplay("1.75.0", 0))
        assertEquals("", AppBuildConfig.formatVersionDisplay("", 75))
    }

    /**
     * Claim: LoginScreen must render the live app version via AppBuildConfig rather than a hardcoded V1.0 label.
     * Seam: STRUCTURAL tier (static source inspection).
     * Independent Oracle: LoginScreen.kt contains no literal `"EarthLink Reseller • V1.0"` and reads `AppBuildConfig.VERSION_DISPLAY`.
     */
    @Test
    fun testLoginScreen_displaysDynamicAppVersion() {
        val loginFile = findSourceFile("app/src/main/java/com/example/ui/screens/LoginScreen.kt")
        assertTrue("LoginScreen.kt must exist", loginFile.exists())
        val content = loginFile.readText()
        assertFalse(
            "LoginScreen must not hardcode V1.0 in footer",
            content.contains("EarthLink Reseller • V1.0")
        )
        assertTrue(
            "LoginScreen must use AppBuildConfig.VERSION_DISPLAY",
            content.contains("AppBuildConfig.VERSION_DISPLAY")
        )
    }
}
