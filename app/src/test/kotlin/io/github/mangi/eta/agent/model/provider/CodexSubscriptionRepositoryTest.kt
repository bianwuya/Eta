package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.auth.ProviderAuthException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.repository.CodexSubscriptionEntry
import io.github.mangi.eta.data.repository.CodexSubscriptionIndex
import io.github.mangi.eta.data.repository.CodexSubscriptionPool
import io.github.mangi.eta.data.repository.CodexSubscriptionRepository
import org.junit.Assert.*
import org.junit.Test

class CodexSubscriptionRepositoryTest {
    @Test fun restoringAfterOfficialLoginDoesNotAliasTwoLegacyAccountsToTheSameSlot() {
        val f = CodexSubscriptionTestFixture()
        val old = requireNotNull(f.store.pool)
        val entries = old.accounts.map { if (it.accountId == "first") it.copy(credentialSlotId = "fixture") else it }
        f.store.legacy = CodexSubscriptionRepository.JSON.encodeToString(CodexSubscriptionIndex(listOf(old.copy(accounts = entries, selectedAccountId = "backup"))))
        f.store.pool = null
        f.storage.write("fixture", f.credential("backup"))
        val views = f.repository.views("fixture")
        assertEquals(3, views.size)
        assertTrue(views.first { it.accountId == "backup" }.loggedIn)
        assertFalse(views.first { it.accountId == "first" }.loggedIn)
        assertEquals("fixture", f.repository.binding("fixture").credentialSlotId)
        assertEquals(3, f.repository.pool("fixture").accounts.map { it.credentialSlotId }.distinct().size)
    }
    @Test fun quotaLookupDoesNotSelectADisabledAccount() {
        val f = CodexSubscriptionTestFixture()
        val fixed = f.repository.binding("fixture", "disabled")
        f.repository.openRequest("fixture", fixed, allowDisabled = true)
        assertEquals("first", f.repository.views("fixture").first { it.current }.accountId)
        f.repository.closeRequest(fixed)
    }

    @Test fun aNewOfficialIdentityDoesNotReviveTheOldSelectedCredential() {
        val f = CodexSubscriptionTestFixture()
        f.store.legacy = CodexSubscriptionRepository.JSON.encodeToString(CodexSubscriptionIndex(listOf(requireNotNull(f.store.pool))))
        f.store.pool = null
        f.storage.write("fixture", f.credential("new-official"))
        val views = f.repository.views("fixture")
        assertFalse(views.first { it.accountId == "first" }.loggedIn)
        assertEquals("fixture", f.repository.binding("fixture").credentialSlotId)
    }

    @Test fun allAccountsStayVisibleAndAllCanBeDisabledWithoutLoggingOut() {
        val f = CodexSubscriptionTestFixture()
        f.repository.views("fixture").forEach { f.repository.enable("fixture", it.accountId, false) }
        assertEquals(3, f.repository.views("fixture").size)
        assertTrue(f.repository.views("fixture").all { it.loggedIn && !it.enabled })
        assertThrows(ProviderAuthException::class.java) { f.repository.binding("fixture") }
        assertEquals(3, f.storage.values.size)
    }

    @Test fun disableAndPreferenceAffectNextRequestWhileInflightBindingStaysFixed() {
        val f = CodexSubscriptionTestFixture()
        val binding = f.repository.openRequest("fixture")
        f.repository.enable("fixture", "first", false)
        f.repository.prefer("fixture", "backup")
        assertEquals("first", f.sessions.credential(binding.credentialSlotId)?.accountId)
        assertTrue(f.sessions.isCurrent(binding))
        assertEquals("first", f.repository.views("fixture").first { it.inFlight }.accountId)
        f.repository.closeRequest(binding)
        assertEquals("backup", f.repository.views("fixture").first { it.current }.accountId)
    }

    @Test fun failureOnlyUsesEnabledAvailableSlotsOnce() {
        val f = CodexSubscriptionTestFixture()
        val first = f.repository.binding("fixture")
        val next = requireNotNull(f.repository.reject(first, f.clock + 1000, setOf(first.credentialSlotId)))
        assertEquals("backup", f.sessions.credential(next.credentialSlotId)?.accountId)
        assertNull(f.repository.reject(next, f.clock + 1000, setOf(first.credentialSlotId, next.credentialSlotId)))
        f.clock += 1001
        assertEquals(first.credentialSlotId, f.repository.binding("fixture").credentialSlotId)
    }

    @Test fun disabledAutomaticSwitchDoesNotPickABackupAfterRejection() {
        val f = CodexSubscriptionTestFixture(auto = false)
        val first = f.repository.binding("fixture")
        assertNull(f.repository.reject(first, Long.MAX_VALUE, setOf(first.credentialSlotId)))
        assertThrows(ProviderAuthException::class.java) { f.repository.binding("fixture") }
        f.repository.prefer("fixture", "backup")
        assertEquals("backup", f.repository.views("fixture").first { it.current }.accountId)
    }

    @Test fun activeAccountCannotBeRemovedButCanBeDisabled() {
        val f = CodexSubscriptionTestFixture()
        val binding = f.repository.openRequest("fixture")
        assertThrows(ProviderAuthException::class.java) { f.repository.remove("fixture", "first", AgentRunController()) }
        f.repository.enable("fixture", "first", false)
        f.repository.closeRequest(binding)
        f.repository.remove("fixture", "first", AgentRunController())
        assertEquals(2, f.repository.views("fixture").size)
        assertFalse(f.sessions.isCurrent(binding))
    }

    @Test fun renameReorderAndAddingKeepIndependentEnableValues() {
        val f = CodexSubscriptionTestFixture()
        f.repository.rename("fixture", "disabled", "日常")
        f.repository.move("fixture", "disabled", -1)
        f.repository.login("fixture", AgentRunController(), {})
        val views = f.repository.views("fixture")
        assertEquals(4, views.size)
        assertEquals("日常", views[1].label)
        assertFalse(views[1].enabled)
        assertFalse(views.last().enabled)
        assertEquals(4, f.storage.values.size)
    }

    @Test fun reauthenticationRejectsAnotherIdentityAndKeepsOriginalCredential() {
        val f = CodexSubscriptionTestFixture()
        val binding = f.repository.binding("fixture", "first")
        val original = f.storage.read(binding.credentialSlotId)
        assertEquals("oauth_account_mismatch", assertThrows(ProviderAuthException::class.java) {
            f.repository.login("fixture", AgentRunController(), {}, "first")
        }.code)
        assertEquals(original, f.storage.read(binding.credentialSlotId))
        assertEquals(3, f.storage.values.size)
    }

    @Test fun restoresAllLegacyEntriesAndUsesCurrentOfficialRotatedCredential() {
        val f = CodexSubscriptionTestFixture()
        val old = requireNotNull(f.store.pool)
        f.store.legacy = CodexSubscriptionRepository.JSON.encodeToString(CodexSubscriptionIndex(listOf(old)))
        f.store.pool = null
        f.storage.write("fixture", f.credential("first").copy(refreshToken = "newer-rotated"))
        val views = f.repository.views("fixture")
        assertEquals(3, views.size)
        assertTrue(views[0].enabled)
        assertFalse(views[1].enabled)
        assertEquals("fixture", f.repository.binding("fixture").credentialSlotId)
        assertEquals("newer-rotated", f.storage.read("fixture")?.refreshToken)
    }

    @Test fun logoutAndDetachedRecoveryDoNotResurrectTheOldSelectedCredential() {
        val f = CodexSubscriptionTestFixture()
        f.store.legacy = CodexSubscriptionRepository.JSON.encodeToString(CodexSubscriptionIndex(listOf(requireNotNull(f.store.pool))))
        f.store.pool = null
        f.store.completed = true
        assertFalse(f.repository.views("fixture").first().loggedIn)
        assertThrows(ProviderAuthException::class.java) { f.repository.binding("fixture") }
        val g = CodexSubscriptionTestFixture()
        g.store.legacy = f.store.legacy; g.store.pool = null; g.store.detached = true
        assertTrue(g.repository.views("fixture").isEmpty())
    }

    @Test fun slotGenerationStopsAnOldRequestFromUsingAReplacementLogin() {
        val f = CodexSubscriptionTestFixture()
        val binding = f.repository.binding("fixture")
        f.sessions.install(binding.credentialSlotId, f.credential("first"))
        assertThrows(ProviderAuthException::class.java) { f.token(binding, AgentRunController(), null) }
    }
}
