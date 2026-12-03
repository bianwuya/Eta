package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.auth.*
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.repository.*
import java.util.concurrent.ConcurrentHashMap

internal class CodexSubscriptionTestFixture(auto: Boolean = true) {
    val storage = MemoryStorage()
    val store = MemoryStore()
    var clock = System.currentTimeMillis()
    var loginCredential = credential("new")
    var refreshes = 0
    val sessions = ProviderCredentialSessions(storage, object : ProviderOAuthClient {
        override fun login(provider: OAuthProvider, controller: AgentRunController, onPrompt: (ProviderLoginPrompt) -> Unit) = loginCredential
        override fun refresh(credential: ProviderCredential, controller: AgentRunController): ProviderCredential {
            refreshes++
            return credential.copy(expiresAt = clock + 3600000)
        }
        override fun revoke(credential: ProviderCredential, controller: AgentRunController): Boolean? = true
    }) { clock }
    val repository = CodexSubscriptionRepository(sessions, store) { clock }

    init {
        val entries = listOf("first", "backup", "disabled").mapIndexed { index, id ->
            val slot = "fixture#account:00000000-0000-0000-0000-00000000000${index + 1}"
            storage.write(slot, credential(id))
            CodexSubscriptionEntry(id, slot, id, id, id, enabled = index < 2)
        }
        store.pool = CodexSubscriptionPool("fixture", entries, "first", auto)
    }

    fun token(binding: ProviderCredentialBinding, controller: AgentRunController, rejected: String?) =
        repository.accessToken(binding, controller, rejected)

    fun credential(id: String) = ProviderCredential(ProviderAuthModes.OPENAI_CHATGPT, CodexOAuth.CLIENT_ID,
        subject = id, accountId = id, email = "$id@example.invalid", accessToken = CodexOAuthFixture.accessToken(id),
        refreshToken = "fixture-refresh-$id", expiresAt = System.currentTimeMillis() + 3600000)

    class MemoryStorage : ProviderCredentialStorage {
        val values = ConcurrentHashMap<String, ProviderCredential>()
        override fun read(providerId: String) = values[providerId]
        override fun write(providerId: String, credential: ProviderCredential) { values[providerId] = credential }
        override fun delete(providerId: String) { values.remove(providerId) }
    }
    class MemoryStore : CodexSubscriptionStore {
        var pool: CodexSubscriptionPool? = null
        var legacy: String? = null
        var detached = false
        var completed = false
        override fun read(providerId: String) = pool?.takeIf { it.providerId == providerId }
        override fun write(pool: CodexSubscriptionPool) { this.pool = pool }
        override fun legacyIndex() = legacy
        override fun legacyDetached() = detached
        override fun legacyCompleted(providerId: String) = completed
    }
}
