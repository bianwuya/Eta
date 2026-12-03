package io.github.mangi.eta.data.repository

import android.content.Context
import android.util.AtomicFile
import io.github.mangi.eta.agent.auth.DeviceLegacyCodexMigrationState
import io.github.mangi.eta.agent.auth.ProviderAccountSummary
import io.github.mangi.eta.agent.auth.ProviderAuthException
import io.github.mangi.eta.agent.auth.ProviderCredential
import io.github.mangi.eta.agent.auth.ProviderCredentialBinding
import io.github.mangi.eta.agent.auth.ProviderCredentialSessions
import io.github.mangi.eta.agent.auth.ProviderLoginPrompt
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.ProviderAuthModes
import java.io.File
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class CodexSubscriptionEntry(
    val accountId: String,
    val credentialSlotId: String,
    val name: String = "",
    val identitySubject: String? = null,
    val identityAccountId: String? = null,
    val email: String? = null,
    val displayName: String? = null,
    val enabled: Boolean = false,
    val requiresLogin: Boolean = false,
)

@Serializable
internal data class CodexSubscriptionPool(
    val providerId: String,
    val accounts: List<CodexSubscriptionEntry> = emptyList(),
    val selectedAccountId: String? = null,
    val autoSwitch: Boolean = true,
)

@Serializable
internal data class CodexSubscriptionIndex(val pools: List<CodexSubscriptionPool> = emptyList())

internal data class CodexSubscriptionView(
    val accountId: String,
    val name: String,
    val email: String?,
    val enabled: Boolean,
    val loggedIn: Boolean,
    val current: Boolean,
    val inFlight: Boolean,
    val unavailableUntil: Long?,
    val plan: String? = null,
) {
    val label: String get() = name.ifBlank { email ?: "未命名订阅" }
}

internal interface CodexSubscriptionStore {
    fun read(providerId: String): CodexSubscriptionPool?
    fun write(pool: CodexSubscriptionPool)
    fun legacyIndex(): String? = null
    fun legacyDetached(): Boolean = false
    fun legacyCompleted(providerId: String): Boolean = false
}

/** One index coordinates UI controls and request leases. Tokens remain in the existing encrypted slots. */
internal class CodexSubscriptionRepository(
    private val sessions: ProviderCredentialSessions,
    private val store: CodexSubscriptionStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = ReentrantLock()
    private val blocked = mutableMapOf<String, Long>()
    private val active = mutableMapOf<String, Int>()
    private val current = mutableMapOf<String, String>()
    private val epochs = mutableMapOf<String, Long>()
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()

    fun pool(providerId: String): CodexSubscriptionPool = lock.withLock { load(providerId) }

    fun views(providerId: String): List<CodexSubscriptionView> = lock.withLock {
        val pool = load(providerId)
        val chosen = current[providerId]?.takeIf { id -> pool.accounts.any { it.accountId == id && (active[it.credentialSlotId] ?: 0) > 0 } }
            ?: candidate(pool)?.accountId
        pool.accounts.map { entry ->
            val summary = summary(entry)
            CodexSubscriptionView(entry.accountId, entry.name, summary?.email ?: entry.email, entry.enabled,
                usableCredential(entry), entry.accountId == chosen, (active[entry.credentialSlotId] ?: 0) > 0,
                blocked[entry.credentialSlotId]?.takeIf { it > now() })
        }
    }

    fun account(providerId: String): ProviderAccountSummary? = lock.withLock {
        candidate(load(providerId))?.let(::summary)
    }

    fun binding(providerId: String, accountId: String? = null): ProviderCredentialBinding = lock.withLock {
        val pool = load(providerId)
        val entry = if (accountId == null) candidate(pool) else pool.accounts.find { it.accountId == accountId }
        if (entry == null || !usableCredential(entry)) throw unavailable()
        sessions.binding(entry.credentialSlotId, MODE, providerId)
    }

    fun openRequest(providerId: String, fixed: ProviderCredentialBinding? = null, allowDisabled: Boolean = false): ProviderCredentialBinding = lock.withLock {
        val binding = fixed ?: binding(providerId)
        require(binding.providerId == providerId && binding.authMode == MODE)
        val entry = load(providerId).accounts.find { it.credentialSlotId == binding.credentialSlotId }
            ?: throw unavailable()
        if (!allowDisabled && (!entry.enabled || (blocked[entry.credentialSlotId] ?: 0) > now())) throw unavailable()
        if (!sessions.isCurrent(binding)) throw unavailable()
        active[binding.credentialSlotId] = (active[binding.credentialSlotId] ?: 0) + 1
        if (!allowDisabled) current[providerId] = entry.accountId
        changed()
        binding
    }

    fun closeRequest(binding: ProviderCredentialBinding) = lock.withLock {
        val count = (active[binding.credentialSlotId] ?: 0) - 1
        if (count <= 0) active.remove(binding.credentialSlotId) else active[binding.credentialSlotId] = count
        changed()
    }

    fun accessToken(binding: ProviderCredentialBinding, controller: AgentRunController, rejected: String?): String =
        sessions.accessToken(binding, controller, rejected)

    /** Only header-level 429/expired-login rejections may request a replacement; each slot is tried once. */
    fun reject(binding: ProviderCredentialBinding, until: Long, attempted: Set<String>): ProviderCredentialBinding? = lock.withLock {
        blocked[binding.credentialSlotId] = until
        val pool = load(binding.providerId)
        changed()
        if (!pool.autoSwitch) return null
        val replacement = candidate(pool, attempted) ?: return null
        sessions.binding(replacement.credentialSlotId, MODE, binding.providerId)
    }

    fun updateUsage(providerId: String, accountId: String, blockedUntil: Long?): Unit = lock.withLock {
        val entry = load(providerId).accounts.find { it.accountId == accountId } ?: return@withLock
        if (blockedUntil == null) blocked.remove(entry.credentialSlotId) else blocked[entry.credentialSlotId] = blockedUntil
        changed()
    }

    fun enable(providerId: String, id: String, enabled: Boolean) = edit(providerId) { pool ->
        requireEntry(pool, id)
        val entries = pool.accounts.map { if (it.accountId == id) it.copy(enabled = enabled) else it }
        val selection = pool.selectedAccountId?.takeIf { selected -> entries.any { it.accountId == selected && it.enabled } }
            ?: entries.firstOrNull { it.enabled }?.accountId
        pool.copy(accounts = entries, selectedAccountId = selection)
    }

    fun autoSwitch(providerId: String, value: Boolean) = edit(providerId) { it.copy(autoSwitch = value) }

    fun prefer(providerId: String, id: String) = edit(providerId) { pool ->
        val entry = requireEntry(pool, id)
        require(entry.enabled && usableCredential(entry)) { "请先启用并登录此订阅" }
        pool.copy(accounts = listOf(entry) + pool.accounts.filterNot { it.accountId == id }, selectedAccountId = id)
    }

    fun rename(providerId: String, id: String, name: String) = edit(providerId) { pool ->
        require(name.trim().isNotBlank() && name.trim().length <= 40) { "订阅名称须为1至40个字符" }
        requireEntry(pool, id)
        pool.copy(accounts = pool.accounts.map { if (it.accountId == id) it.copy(name = name.trim()) else it })
    }

    fun move(providerId: String, id: String, offset: Int) = edit(providerId) { pool ->
        require(offset == -1 || offset == 1)
        val entries = pool.accounts.toMutableList()
        val index = entries.indexOf(requireEntry(pool, id))
        val target = index + offset
        if (target in entries.indices) entries.add(target, entries.removeAt(index))
        pool.copy(accounts = entries, selectedAccountId = entries.firstOrNull { it.enabled }?.accountId)
    }

    fun login(providerId: String, controller: AgentRunController, onPrompt: (ProviderLoginPrompt) -> Unit,
        targetId: String? = null): ProviderAccountSummary {
        val epoch = lock.withLock { epochs[providerId] ?: 0L }
        val target = lock.withLock { targetId?.let { requireEntry(load(providerId), it) } ?: run { load(providerId); null } }
        // Authorize into a temporary encrypted slot; cancellation never replaces an existing account.
        val temporary = "$providerId#account:${UUID.randomUUID()}"
        try {
            val credential = sessions.loginCredential(temporary, MODE, controller, onPrompt) { credential ->
                require(!credential.subject.isNullOrBlank() && !credential.accountId.isNullOrBlank() && credential.planEnabled) { "未取得有效订阅身份" }
                if (target != null && (credential.subject != target.identitySubject || credential.accountId != target.identityAccountId)) {
                    throw ProviderAuthException("oauth_account_mismatch", "登录账号与此订阅不一致，请改为添加订阅")
                }
            }
            controller.throwIfCancelled()
            lock.withLock {
                val pool = load(providerId)
                if ((epochs[providerId] ?: 0L) != epoch) throw ProviderAuthException("oauth_session_changed", "订阅连接已变更，请重新登录")
                val existing = target?.let { requireEntry(pool, it.accountId) }
                    ?: pool.accounts.find { it.identitySubject == credential.subject && it.identityAccountId == credential.accountId }
                if (existing != null) {
                    if ((active[existing.credentialSlotId] ?: 0) > 0) throw ProviderAuthException("oauth_account_busy", "此订阅正在处理请求，请完成后重新登录")
                    sessions.install(existing.credentialSlotId, credential)
                    store.write(pool.copy(accounts = pool.accounts.map { if (it.accountId == existing.accountId) it.copy(
                        email = credential.email, displayName = credential.displayName, requiresLogin = false) else it }))
                    blocked.remove(existing.credentialSlotId)
                } else {
                    val entry = CodexSubscriptionEntry(UUID.randomUUID().toString(), temporary,
                        credential.email?.substringBefore('@') ?: "订阅 ${pool.accounts.size + 1}", credential.subject,
                        credential.accountId, credential.email, credential.displayName)
                    store.write(pool.copy(accounts = pool.accounts + entry))
                    changed()
                    return credential.summary()
                }
                changed()
            }
            return credential.summary()
        } finally {
            val adopted = lock.withLock { store.read(providerId)?.accounts?.any { it.credentialSlotId == temporary } == true }
            if (!adopted) sessions.forget(temporary)
        }
    }

    fun remove(providerId: String, id: String, controller: AgentRunController): Boolean? {
        val entry = lock.withLock {
            val pool = load(providerId)
            val entry = requireEntry(pool, id)
            if ((active[entry.credentialSlotId] ?: 0) > 0) throw ProviderAuthException("oauth_account_busy", "当前请求结束后才能退出此订阅")
            store.write(pool.copy(accounts = pool.accounts.filterNot { it.accountId == id }, selectedAccountId = pool.selectedAccountId?.takeUnless { it == id }))
            blocked.remove(entry.credentialSlotId)
            changed()
            entry
        }
        return try { sessions.disconnect(entry.credentialSlotId, MODE, controller) }
        finally { sessions.forget(entry.credentialSlotId) }
    }

    fun forget(providerId: String) = lock.withLock {
        epochs[providerId] = (epochs[providerId] ?: 0L) + 1
        // Cleanup must not read/decrypt or import a stale credential first.
        val old = store.read(providerId) ?: if (store.legacyDetached()) null else store.legacyIndex()?.takeIf(String::isNotBlank)?.let {
            try { JSON.decodeFromString<CodexSubscriptionIndex>(it).pools.singleOrNull { pool -> pool.providerId == providerId } }
            catch (_: Exception) { throw ProviderAuthException("oauth_accounts_unreadable", "订阅列表无法读取，未清理任何凭据") }
        }
        old?.let(::validate)
        // Retain an empty tombstone only after every old slot is invalidated successfully.
        old?.accounts?.forEach { sessions.forget(it.credentialSlotId); blocked.remove(it.credentialSlotId) }
        sessions.forget(providerId)
        store.write(CodexSubscriptionPool(providerId))
        changed()
    }

    private fun edit(providerId: String, action: (CodexSubscriptionPool) -> CodexSubscriptionPool) = lock.withLock {
        store.write(action(load(providerId)))
        changed()
    }

    private fun changed() { revision.value += 1 }
    private fun summary(entry: CodexSubscriptionEntry) = sessions.account(entry.credentialSlotId, MODE)
    private fun usableCredential(entry: CodexSubscriptionEntry): Boolean {
        if (entry.requiresLogin) return false
        val credential = sessions.credential(entry.credentialSlotId) ?: return false
        return credential.authMode == MODE && !credential.subject.isNullOrBlank() && credential.accessToken.isNotBlank() &&
            credential.planEnabled && credential.subject == entry.identitySubject && credential.accountId == entry.identityAccountId
    }
    private fun candidate(pool: CodexSubscriptionPool, excluded: Set<String> = emptySet()) = pool.accounts.firstOrNull {
        (pool.autoSwitch || it.accountId == (pool.selectedAccountId ?: pool.accounts.firstOrNull()?.accountId)) &&
        it.enabled && it.credentialSlotId !in excluded && (blocked[it.credentialSlotId] ?: 0) <= now() && usableCredential(it)
    }
    private fun requireEntry(pool: CodexSubscriptionPool, id: String) = pool.accounts.find { it.accountId == id }
        ?: throw ProviderAuthException("oauth_account_missing", "订阅不存在，请刷新后重试")
    private fun unavailable() = ProviderAuthException("oauth_account_required", "没有可用的已启用订阅，请检查订阅开关、登录状态和额度")

    private fun load(providerId: String): CodexSubscriptionPool {
        require(providerId.isNotBlank())
        store.read(providerId)?.let { validate(it); return it }
        val legacy = if (store.legacyDetached()) null else store.legacyIndex()?.takeIf(String::isNotBlank)?.let {
            try {
                require(it.length <= MAX_INDEX)
                JSON.decodeFromString<CodexSubscriptionIndex>(it).pools.singleOrNull { pool -> pool.providerId == providerId }
            } catch (_: Exception) { throw ProviderAuthException("oauth_accounts_unreadable", "旧订阅列表无法读取，原资料已保留") }
        }
        legacy?.let(::validate)
        val official = sessions.credential(providerId)?.takeIf { it.authMode == MODE }
        var entries = legacy?.accounts.orEmpty().map { it.copy(enabled = it.accountId == legacy?.selectedAccountId) }
        if (official != null) {
            val matching = if (official.accessToken.isBlank()) entries.find {
                it.accountId == legacy?.selectedAccountId && it.identitySubject == official.subject
            } else entries.find { it.identitySubject == official.subject && it.identityAccountId == official.accountId }
            if (matching != null) entries = entries.map {
                when {
                    it.accountId == matching.accountId -> it.copy(credentialSlotId = providerId)
                    it.credentialSlotId == providerId -> it.copy(
                        credentialSlotId = "$providerId#account:${UUID.randomUUID()}", requiresLogin = true)
                    else -> it
                }
            }
            else {
                // A newer single-account login/logout is authoritative over the old selected slot.
                entries = entries.map {
                    if (it.credentialSlotId == providerId) it.copy(credentialSlotId = "$providerId#account:${UUID.randomUUID()}", requiresLogin = true)
                    else if (it.accountId == legacy?.selectedAccountId) it.copy(requiresLogin = true) else it
                }
                entries = listOf(fromCredential(providerId, official)) + entries
            }
        } else if (store.legacyCompleted(providerId)) {
            entries = entries.map { if (it.accountId == legacy?.selectedAccountId) it.copy(requiresLogin = true) else it }
        }
        val ordered = entries.sortedByDescending { it.accountId == legacy?.selectedAccountId }
        return CodexSubscriptionPool(providerId, ordered, ordered.firstOrNull()?.accountId).also { validate(it); store.write(it) }
    }

    private fun fromCredential(providerId: String, credential: ProviderCredential) = CodexSubscriptionEntry(
        UUID.randomUUID().toString(), providerId, credential.email?.substringBefore('@').orEmpty(), credential.subject,
        credential.accountId, credential.email, credential.displayName, enabled = credential.accessToken.isNotBlank(),
    )

    private fun validate(pool: CodexSubscriptionPool) {
        require(pool.accounts.size <= 100 && pool.accounts.map { it.accountId }.distinct().size == pool.accounts.size)
        require(pool.accounts.map { it.credentialSlotId }.distinct().size == pool.accounts.size)
        pool.accounts.forEach { entry ->
            require(entry.accountId.isNotBlank())
            require(entry.credentialSlotId == pool.providerId || entry.credentialSlotId.startsWith("${pool.providerId}#account:") &&
                runCatching { UUID.fromString(entry.credentialSlotId.substringAfter("#account:")).toString() == entry.credentialSlotId.substringAfter("#account:").lowercase() }.getOrDefault(false))
        }
    }

    companion object {
        private const val MODE = ProviderAuthModes.OPENAI_CHATGPT
        internal const val MAX_INDEX = 2_000_000
        internal val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

/** No-backup index is atomic and cannot import credentials following a portable backup restore. */
internal class DeviceCodexSubscriptionStore(context: Context) : CodexSubscriptionStore {
    private val file = AtomicFile(File(context.applicationContext.noBackupFilesDir, "codex_subscriptions_v2.json"))
    private val legacy = DeviceLegacyCodexMigrationState(context)
    override fun legacyIndex() = legacy.index()
    override fun legacyDetached() = legacy.detached()
    override fun legacyCompleted(providerId: String) = legacy.completed(providerId)
    @Synchronized override fun read(providerId: String) = index().pools.find { it.providerId == providerId }
    @Synchronized override fun write(pool: CodexSubscriptionPool) {
        val index = index()
        val bytes = CodexSubscriptionRepository.JSON.encodeToString(index.copy(pools = index.pools.filterNot { it.providerId == pool.providerId } + pool)).toByteArray()
        require(bytes.size <= CodexSubscriptionRepository.MAX_INDEX)
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) } catch (error: Exception) { file.failWrite(output); throw error }
    }
    private fun index(): CodexSubscriptionIndex {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return CodexSubscriptionIndex()
        return try { file.openRead().use {
            val bytes = it.readNBytes(CodexSubscriptionRepository.MAX_INDEX + 1)
            require(bytes.size <= CodexSubscriptionRepository.MAX_INDEX)
            CodexSubscriptionRepository.JSON.decodeFromString<CodexSubscriptionIndex>(bytes.toString(Charsets.UTF_8))
        } } catch (_: Exception) { throw ProviderAuthException("oauth_accounts_unreadable", "订阅列表无法读取，原资料已保留") }
    }
}
