package io.github.mangi.eta.agent.auth

import android.app.Application
import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class DeviceLegacyCodexMigrationStateTest {
    @Test
    fun completionSurvivesRecreationWithoutChangingTheLegacyIndex() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("eta_agent_preferences", Context.MODE_PRIVATE)
        val fixtureIndex = """{"pools":[]}"""
        assertTrue(prefs.edit().putString("codex_accounts_v1", fixtureIndex)
            .putBoolean("codex_accounts_recovery_detached", true).commit())
        val provider = "fixture-${UUID.randomUUID()}"
        val first = DeviceLegacyCodexMigrationState(context)
        assertEquals(fixtureIndex, first.index())
        assertTrue(first.detached())
        assertFalse(first.completed(provider))
        first.markCompleted(provider)
        first.markCompleted(provider)

        val restarted = DeviceLegacyCodexMigrationState(context)
        assertTrue(restarted.completed(provider))
        assertFalse(restarted.completed("another-$provider"))
        assertEquals(fixtureIndex, prefs.getString("codex_accounts_v1", null))
        assertEquals(setOf("codex_accounts_v1", "codex_accounts_recovery_detached"), prefs.all.keys)
        val marker = marker(context, provider)
        assertEquals("complete-v1\n", marker.readText())
        assertFalse(marker.name.contains(provider))
        assertFalse(context.filesDir.walkTopDown().any { it.name == marker.name })
    }

    @Test
    fun atomicFileBackupRecoversCompletionAndCorruptMarkerIsSurfaced() {
        val context = RuntimeEnvironment.getApplication()
        val provider = "fixture-${UUID.randomUUID()}"
        DeviceLegacyCodexMigrationState(context).markCompleted(provider)
        val marker = marker(context, provider)
        val previous = File(marker.path + ".bak")
        assertTrue(marker.renameTo(previous))
        marker.writeText("unfinished-write")
        assertTrue(DeviceLegacyCodexMigrationState(context).completed(provider))
        assertEquals("complete-v1\n", marker.readText())
        assertFalse(previous.exists())
        marker.writeText("invalid-marker")
        assertThrows(IllegalStateException::class.java) {
            DeviceLegacyCodexMigrationState(context).completed(provider)
        }
        assertEquals("invalid-marker", marker.readText())
    }

    @Test
    fun unavailableMarkerDirectoryFailsWithoutWritingAFalseCompletion() {
        val context = RuntimeEnvironment.getApplication()
        val directory = File(context.noBackupFilesDir, "provider_credential_migrations")
        if (directory.isDirectory) assertTrue(directory.deleteRecursively())
        directory.writeText("fixture-blocked-directory")
        val provider = "fixture-${UUID.randomUUID()}"
        try {
            assertThrows(IllegalStateException::class.java) {
                DeviceLegacyCodexMigrationState(context).markCompleted(provider)
            }
            assertEquals("fixture-blocked-directory", directory.readText())
            assertFalse(DeviceLegacyCodexMigrationState(context).completed(provider))
        } finally {
            assertTrue(directory.delete())
        }
    }

    private fun marker(context: Context, provider: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(provider.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(context.noBackupFilesDir, "provider_credential_migrations/$hash.done")
    }
}
