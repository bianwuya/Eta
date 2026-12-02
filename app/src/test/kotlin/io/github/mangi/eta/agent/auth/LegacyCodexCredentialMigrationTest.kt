package io.github.mangi.eta.agent.auth

import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.ProviderAuthModes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyCodexCredentialMigrationTest {
    @Test
    fun selectedIndependentSlotBecomesTheOfficialSessionWithoutDeletingLegacyCredentials() {
        val original = credential()
        val storage = MemoryStorage().apply { seed(SLOT, original) }
        val state = MemoryState(index())
        val sessions = ProviderCredentialSessions(LegacyCodexCredentialMigration(storage, state), NoNetworkOAuth) { NOW }

        assertEquals("fixture-access", sessions.accessToken(PROVIDER, AUTH, AgentRunController()))
        assertFalse(requireNotNull(sessions.account(PROVIDER, AUTH)).needsReauthentication)
        assertEquals(original, storage.peek(PROVIDER))
        assertEquals(original, storage.peek(SLOT))
        assertTrue(state.completed(PROVIDER))
        assertEquals(1, storage.writes.get())
        assertEquals(0, storage.deletes.get())
    }

    @Test
    fun anExistingOfficialCredentialIncludingLoggedOutStateIsNeverOverwritten() {
        listOf(credential().copy(subject = "official-subject"), credential().withoutTokens()).forEach { official ->
            val storage = MemoryStorage().apply { seed(SLOT, credential()); seed(PROVIDER, official) }
            val state = MemoryState("invalid old index is irrelevant")
            assertEquals(official, LegacyCodexCredentialMigration(storage, state).read(PROVIDER))
            assertEquals(official, storage.peek(PROVIDER))
            assertEquals(0, storage.writes.get())
            assertEquals(0, state.indexReads.get())
        }
    }

    @Test
    fun onlyTheExactSelectedAccountOfTheExactProviderCanMigrate() {
        val firstSlot = "$PROVIDER#account:00000000-0000-0000-0000-000000000001"
        val storage = MemoryStorage().apply {
            seed(firstSlot, credential().copy(accessToken = "unselected"))
            seed(SLOT, credential())
        }
        val state = MemoryState("""{"pools":[{"providerId":"$PROVIDER","selectedAccountId":"selected","accounts":[${entry("first", firstSlot)},${entry("selected", SLOT)}]}]}""")
        assertEquals("fixture-access", LegacyCodexCredentialMigration(storage, state).read(PROVIDER)?.accessToken)
        assertEquals("unselected", storage.peek(firstSlot)?.accessToken)

        listOf(
            index(selected = "missing"),
            index(selected = null),
            index(provider = "other-provider"),
        ).forEach { raw ->
            val target = MemoryStorage().apply { seed(SLOT, credential()) }
            val noSelection = MemoryState(raw)
            assertNull(LegacyCodexCredentialMigration(target, noSelection).read(PROVIDER))
            assertNull(target.peek(PROVIDER))
            assertFalse(noSelection.completed(PROVIDER))
            assertEquals(0, target.writes.get())
        }
    }

    @Test
    fun detachedRecoveryAndCompletedMigrationDoNotRecreateAnAccount() {
        listOf(
            MemoryState(index()).apply { recoveryDetached = true },
            MemoryState(index()).apply { done += PROVIDER },
        ).forEach { state ->
            val storage = MemoryStorage().apply { seed(SLOT, credential()) }
            assertNull(LegacyCodexCredentialMigration(storage, state).read(PROVIDER))
            assertEquals(credential(), storage.peek(SLOT))
            assertEquals(0, storage.writes.get())
        }
    }

    @Test
    fun foreignSlotsAndMismatchedOrUnverifiedIdentityFailWithoutWriting() {
        val badIndexes = listOf(
            index(slot = "other-provider#account:00000000-0000-0000-0000-000000000002"),
            index(slot = "$PROVIDER#account:not-a-uuid"),
            index(subject = "different-subject"),
            index(account = "different-account"),
            index(subject = null),
            index(account = null),
            "{invalid-json",
        )
        badIndexes.forEach { raw ->
            val storage = MemoryStorage().apply {
                seed(SLOT, credential())
                seed("other-provider#account:00000000-0000-0000-0000-000000000002", credential())
                seed("$PROVIDER#account:not-a-uuid", credential())
            }
            val state = MemoryState(raw)
            assertThrows(ProviderAuthException::class.java) {
                LegacyCodexCredentialMigration(storage, state).read(PROVIDER)
            }
            assertNull(storage.peek(PROVIDER))
            assertEquals(0, storage.writes.get())
            assertFalse(state.completed(PROVIDER))
            assertEquals(credential(), storage.peek(SLOT))
        }
    }

    @Test
    fun missingLegacyCredentialDoesNotMarkMigrationComplete() {
        val storage = MemoryStorage()
        val state = MemoryState(index())
        assertNull(LegacyCodexCredentialMigration(storage, state).read(PROVIDER))
        assertFalse(state.completed(PROVIDER))
        assertEquals(0, storage.writes.get())
    }

    @Test
    fun legacyReadFailurePreservesSourceAndDoesNotCreateOrMarkTheTarget() {
        val storage = MemoryStorage().apply { seed(SLOT, credential()); failRead = SLOT }
        val state = MemoryState(index())
        assertThrows(ProviderAuthException::class.java) { LegacyCodexCredentialMigration(storage, state).read(PROVIDER) }
        assertEquals(credential(), storage.peek(SLOT))
        assertNull(storage.peek(PROVIDER))
        assertFalse(state.completed(PROVIDER))
        assertEquals(0, storage.writes.get())
    }

    @Test
    fun migrationWriteFailurePreservesTheLegacySlotAndLeavesNoCompletionMarker() {
        val storage = MemoryStorage().apply { seed(SLOT, credential()); failWrite = PROVIDER }
        val state = MemoryState(index())
        assertThrows(ProviderAuthException::class.java) { LegacyCodexCredentialMigration(storage, state).read(PROVIDER) }
        assertEquals(credential(), storage.peek(SLOT))
        assertNull(storage.peek(PROVIDER))
        assertFalse(state.completed(PROVIDER))
    }

    @Test
    fun readbackFailureRollsBackTheNewTargetAndKeepsTheSourceRetryable() {
        val storage = MemoryStorage().apply { seed(SLOT, credential()); failReadback = true }
        val state = MemoryState(index())
        assertThrows(ProviderAuthException::class.java) { LegacyCodexCredentialMigration(storage, state).read(PROVIDER) }
        assertEquals(credential(), storage.peek(SLOT))
        assertNull(storage.peek(PROVIDER))
        assertFalse(state.completed(PROVIDER))
        storage.failReadback = false
        assertNotNull(LegacyCodexCredentialMigration(storage, state).read(PROVIDER))
    }

    @Test
    fun unequalReadbackAndMarkerFailureCannotReportACompletedMigration() {
        listOf("readback", "marker").forEach { failure ->
            val storage = MemoryStorage().apply { seed(SLOT, credential()); corruptReadback = failure == "readback" }
            val state = MemoryState(index()).apply { failMark = failure == "marker" }
            assertThrows(ProviderAuthException::class.java) { LegacyCodexCredentialMigration(storage, state).read(PROVIDER) }
            assertNull(storage.peek(PROVIDER))
            assertEquals(credential(), storage.peek(SLOT))
            assertFalse(state.completed(PROVIDER))
        }
    }

    @Test
    fun forgettingAMigratedOrPreviouslyUnopenedProviderDoesNotReviveItFromTheOldPool() {
        listOf(false, true).forEach { migrateFirst ->
            val storage = MemoryStorage().apply { seed(SLOT, credential()) }
            val state = MemoryState(index())
            val adapter = LegacyCodexCredentialMigration(storage, state)
            if (migrateFirst) assertNotNull(adapter.read(PROVIDER))
            ProviderCredentialSessions(adapter, NoNetworkOAuth) { NOW }.forget(PROVIDER)
            assertNull(LegacyCodexCredentialMigration(storage, state).read(PROVIDER))
            assertEquals(credential(), storage.peek(SLOT))
            assertTrue(state.completed(PROVIDER))
        }
    }

    @Test
    fun explicitLogoutAndLoginBlockLegacyResurrectionEvenIfTheTargetIsLaterMissing() {
        val storage = MemoryStorage().apply { seed(SLOT, credential()) }
        val state = MemoryState(index())
        val adapter = LegacyCodexCredentialMigration(storage, state)
        val loggedOut = credential().withoutTokens()
        adapter.write(PROVIDER, loggedOut)
        assertEquals(loggedOut, adapter.read(PROVIDER))
        storage.removeDirectly(PROVIDER)
        assertNull(LegacyCodexCredentialMigration(storage, state).read(PROVIDER))
        assertEquals(credential(), storage.peek(SLOT))
        assertTrue(state.completed(PROVIDER))
    }

    @Test
    fun failureToPersistAnExplicitActionMarkerDoesNotChangeStoredCredentials() {
        val storage = MemoryStorage().apply { seed(SLOT, credential()); seed(PROVIDER, credential()) }
        val state = MemoryState(index()).apply { failMark = true }
        val adapter = LegacyCodexCredentialMigration(storage, state)
        assertThrows(ProviderAuthException::class.java) { adapter.delete(PROVIDER) }
        assertEquals(credential(), storage.peek(PROVIDER))
        assertEquals(0, storage.deletes.get())
        assertThrows(ProviderAuthException::class.java) { adapter.write(PROVIDER, credential().withoutTokens()) }
        assertEquals(credential(), storage.peek(PROVIDER))
        assertEquals(0, storage.writes.get())
    }

    @Test
    fun concurrentAdaptersMigrateTheSelectedCredentialExactlyOnce() {
        val storage = MemoryStorage().apply { seed(SLOT, credential()) }
        val state = MemoryState(index())
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val requests = List(8) {
                pool.submit<ProviderCredential?> {
                    assertTrue(start.await(5, TimeUnit.SECONDS))
                    LegacyCodexCredentialMigration(storage, state).read(PROVIDER)
                }
            }
            start.countDown()
            assertEquals(List(8) { credential() }, requests.map { it.get(5, TimeUnit.SECONDS) })
            assertEquals(1, storage.writes.get())
            assertEquals(1, state.marks.get())
            assertEquals(credential(), storage.peek(SLOT))
        } finally {
            start.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun officialReadFailureIsSurfacedBeforeTheLegacyIndexIsTouched() {
        val storage = MemoryStorage().apply { seed(SLOT, credential()); failRead = PROVIDER }
        val state = MemoryState(index())
        assertThrows(ProviderAuthException::class.java) { LegacyCodexCredentialMigration(storage, state).read(PROVIDER) }
        assertEquals(0, state.indexReads.get())
        assertEquals(0, storage.writes.get())
        assertFalse(state.completed(PROVIDER))
        assertEquals(credential(), storage.peek(SLOT))
    }

    @Test
    fun unusableOrWrongModeLegacyCredentialsNeverBecomeTheOfficialAccount() {
        listOf(
            credential().withoutTokens(),
            credential().copy(authMode = ProviderAuthModes.XAI_GROK),
            credential().copy(clientId = "unverified-client"),
            credential().copy(subject = null),
            credential().copy(accountId = null),
        ).forEach { source ->
            val storage = MemoryStorage().apply { seed(SLOT, source) }
            val state = MemoryState(index())
            assertThrows(ProviderAuthException::class.java) { LegacyCodexCredentialMigration(storage, state).read(PROVIDER) }
            assertNull(storage.peek(PROVIDER))
            assertEquals(source, storage.peek(SLOT))
            assertEquals(0, storage.writes.get())
            assertFalse(state.completed(PROVIDER))
        }
    }

    @Test
    fun compatibilityStateReadFailureCannotWriteAProviderCredential() {
        listOf("detached", "completed", "index").forEach { operation ->
            val storage = MemoryStorage().apply { seed(SLOT, credential()) }
            val state = MemoryState(index()).apply { failStateRead = operation }
            assertThrows(ProviderAuthException::class.java) { LegacyCodexCredentialMigration(storage, state).read(PROVIDER) }
            assertNull(storage.peek(PROVIDER))
            assertEquals(credential(), storage.peek(SLOT))
            assertEquals(0, storage.writes.get())
            assertTrue(state.done.isEmpty())
        }
    }

    @Test
    fun emptyGrokSessionDoesNotReadABrokenCodexIndexWhenReadMigrationIsDisabled() {
        val storage = MemoryStorage()
        val state = MemoryState("{broken-codex-index")
        val adapter = LegacyCodexCredentialMigration(storage, state, migrateOnRead = false)
        val sessions = ProviderCredentialSessions(adapter, NoNetworkOAuth) { NOW }
        assertNull(sessions.account("grok-fixture", ProviderAuthModes.XAI_GROK))
        assertEquals(0, state.indexReads.get())
        assertEquals(0, storage.writes.get())
        assertTrue(state.done.isEmpty())
    }

    private class MemoryStorage : ProviderCredentialStorage {
        private val data = ConcurrentHashMap<String, ProviderCredential>()
        val writes = AtomicInteger()
        val deletes = AtomicInteger()
        var failRead: String? = null
        var failWrite: String? = null
        var failReadback = false
        var corruptReadback = false
        fun seed(id: String, credential: ProviderCredential) { data[id] = credential }
        fun peek(id: String) = data[id]
        fun removeDirectly(id: String) { data.remove(id) }
        override fun read(providerId: String): ProviderCredential? {
            if (failRead == providerId || (providerId == PROVIDER && data.containsKey(PROVIDER) && failReadback))
                throw ProviderAuthException("credential_storage_failed", "fixture read failure")
            val value = data[providerId]
            return if (providerId == PROVIDER && corruptReadback && value != null) value.copy(subject = "readback-mismatch") else value
        }
        override fun write(providerId: String, credential: ProviderCredential) {
            if (failWrite == providerId) throw ProviderAuthException("credential_storage_failed", "fixture write failure")
            writes.incrementAndGet()
            data[providerId] = credential
        }
        override fun delete(providerId: String) { deletes.incrementAndGet(); data.remove(providerId) }
    }

    private class MemoryState(private val raw: String?) : LegacyCodexMigrationState {
        val done = ConcurrentHashMap.newKeySet<String>()
        val marks = AtomicInteger()
        val indexReads = AtomicInteger()
        var recoveryDetached = false
        var failMark = false
        var failStateRead: String? = null
        private fun checkRead(operation: String) {
            if (failStateRead == operation) throw ProviderAuthException("credential_storage_failed", "fixture state read failure")
        }
        override fun index(): String? { checkRead("index"); indexReads.incrementAndGet(); return raw }
        override fun detached(): Boolean { checkRead("detached"); return recoveryDetached }
        override fun completed(providerId: String): Boolean { checkRead("completed"); return providerId in done }
        override fun markCompleted(providerId: String) {
            if (failMark) throw ProviderAuthException("credential_storage_failed", "fixture marker failure")
            done += providerId
            marks.incrementAndGet()
        }
    }

    private object NoNetworkOAuth : ProviderOAuthClient {
        override fun login(provider: OAuthProvider, controller: AgentRunController, onPrompt: (ProviderLoginPrompt) -> Unit): ProviderCredential = error("Unexpected login")
        override fun refresh(credential: ProviderCredential, controller: AgentRunController): ProviderCredential = error("Unexpected refresh")
        override fun revoke(credential: ProviderCredential, controller: AgentRunController) = true
    }

    private companion object {
        const val PROVIDER = "provider-fixture"
        const val SLOT = "$PROVIDER#account:00000000-0000-0000-0000-000000000002"
        const val AUTH = ProviderAuthModes.OPENAI_CHATGPT
        const val NOW = 1_000_000L
        fun credential() = ProviderCredential(
            authMode = AUTH, clientId = CodexOAuth.CLIENT_ID, subject = "fixture-subject", accountId = "fixture-account",
            accessToken = "fixture-access", refreshToken = "fixture-refresh", expiresAt = NOW + 3_600_000,
        )
        fun entry(id: String = "selected", slot: String = SLOT, subject: String? = "fixture-subject", account: String? = "fixture-account"): String =
            """{"accountId":"$id","credentialSlotId":"$slot","identitySubject":${quoted(subject)},"identityAccountId":${quoted(account)}}"""
        fun index(provider: String = PROVIDER, selected: String? = "selected", slot: String = SLOT, subject: String? = "fixture-subject", account: String? = "fixture-account"): String =
            """{"pools":[{"providerId":"$provider","selectedAccountId":${quoted(selected)},"accounts":[${entry(slot = slot, subject = subject, account = account)}]}]}"""
        fun quoted(value: String?) = value?.let { "\"$it\"" } ?: "null"
    }
}
