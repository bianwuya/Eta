package io.github.mangi.eta.data.repository

import android.app.Application
import io.github.mangi.eta.agent.auth.ProviderAuthException
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class CodexSubscriptionDeviceStoreTest {
    @Test fun atomicIndexPersistsEnableValuesAndOrderWithoutTouchingOtherProviders() {
        val context = RuntimeEnvironment.getApplication()
        val store = DeviceCodexSubscriptionStore(context)
        val entry = CodexSubscriptionEntry("first", "fixture", "主力", enabled = true)
        store.write(CodexSubscriptionPool("fixture", listOf(entry), "first", false))
        store.write(CodexSubscriptionPool("other"))
        val restarted = DeviceCodexSubscriptionStore(context)
        assertEquals(listOf(entry), restarted.read("fixture")?.accounts)
        assertFalse(requireNotNull(restarted.read("fixture")).autoSwitch)
        assertNotNull(restarted.read("other"))
        val file = File(context.noBackupFilesDir, "codex_subscriptions_v2.json")
        assertTrue(file.renameTo(File(file.path + ".bak")))
        file.writeText("unfinished")
        assertEquals(listOf(entry), DeviceCodexSubscriptionStore(context).read("fixture")?.accounts)
        file.writeText("corrupt")
        assertThrows(ProviderAuthException::class.java) { DeviceCodexSubscriptionStore(context).read("fixture") }
        assertEquals("corrupt", file.readText())
    }
}
