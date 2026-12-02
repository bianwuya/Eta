package io.github.mangi.eta.agent.auth

import android.content.Context
import android.util.AtomicFile
import io.github.mangi.eta.data.model.ProviderAuthModes
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One-time compatibility state; never stores tokens or account identities. */
internal interface LegacyCodexMigrationState {
    fun index(): String?
    fun detached(): Boolean
    fun completed(providerId: String): Boolean
    fun markCompleted(providerId: String)
}

/**
 * Imports only the formerly selected Codex slot into the official single-account slot.
 * Old ciphertext and the index remain untouched; explicit official actions close migration forever.
 */
internal class LegacyCodexCredentialMigration(
    private val delegate: ProviderCredentialStorage,
    private val state: LegacyCodexMigrationState,
    private val migrateOnRead: Boolean = true,
) : ProviderCredentialStorage {
    override fun read(providerId: String): ProviderCredential? =
        if (migrateOnRead) migrate(providerId) else synchronized(migrationLock) { delegate.read(providerId) }

    /** Production calls this only at Repository entry points whose auth mode is Codex. */
    fun migrate(providerId: String): ProviderCredential? = synchronized(migrationLock) {
        // A logged-out, expired or unreadable official slot is authoritative too.
        delegate.read(providerId)?.let { return@synchronized it }
        val raw = try {
            if (state.completed(providerId) || state.detached()) return@synchronized null
            state.index()?.takeIf(String::isNotBlank) ?: return@synchronized null
        } catch (failure: Exception) {
            throw migrationFailure(failure)
        }
        val selected = selectedEntry(raw, providerId) ?: return@synchronized null
        val source = delegate.read(selected.credentialSlotId) ?: return@synchronized null
        if (source.authMode != ProviderAuthModes.OPENAI_CHATGPT || !source.planEnabled ||
            source.accessToken.isBlank() || source.subject != selected.identitySubject ||
            source.accountId != selected.identityAccountId) {
            throw migrationFailure()
        }
        try {
            // Slot names are authenticated as AAD; rename/copy of ciphertext is invalid.
            delegate.write(providerId, source)
            if (delegate.read(providerId) != source) throw migrationFailure()
            state.markCompleted(providerId)
            source
        } catch (failure: Exception) {
            try {
                delegate.delete(providerId)
            } catch (rollbackFailure: Exception) {
                failure.addSuppressed(rollbackFailure)
            }
            throw migrationFailure(failure)
        }
    }

    override fun write(providerId: String, credential: ProviderCredential) = synchronized(migrationLock) {
        // Persist intent first: a failed marker must not partially sign in/out or overwrite data.
        markCompleted(providerId)
        delegate.write(providerId, credential)
    }

    override fun delete(providerId: String) = synchronized(migrationLock) {
        markCompleted(providerId)
        delegate.delete(providerId)
    }

    private fun markCompleted(providerId: String) {
        try {
            state.markCompleted(providerId)
        } catch (failure: Exception) {
            throw migrationFailure(failure)
        }
    }

    private fun selectedEntry(raw: String, providerId: String): LegacyEntry? {
        return try {
            require(raw.length <= MAX_INDEX_CHARS)
            val index = json.decodeFromString<LegacyIndex>(raw)
            require(index.pools.map { it.providerId }.distinct().size == index.pools.size)
            val pool = index.pools.singleOrNull { it.providerId == providerId } ?: return null
            val selectedId = pool.selectedAccountId?.takeIf(String::isNotBlank) ?: return null
            require(pool.accounts.map { it.accountId }.distinct().size == pool.accounts.size)
            val selected = pool.accounts.singleOrNull { it.accountId == selectedId } ?: return null
            val suffix = selected.credentialSlotId.removePrefix("$providerId#account:")
            require(selected.credentialSlotId.startsWith("$providerId#account:") &&
                UUID.fromString(suffix).toString() == suffix.lowercase())
            require(!selected.identitySubject.isNullOrBlank() && !selected.identityAccountId.isNullOrBlank())
            selected
        } catch (failure: Exception) {
            // Serialization failures may contain source JSON. Retain stage/type, never its message.
            throw migrationFailure(IllegalStateException("legacy_index_validation:" + failure.javaClass.simpleName))
        }
    }

    @Serializable private data class LegacyIndex(val pools: List<LegacyPool>)
    @Serializable private data class LegacyPool(
        val providerId: String,
        val accounts: List<LegacyEntry>,
        val selectedAccountId: String? = null,
    )
    @Serializable private data class LegacyEntry(
        val accountId: String,
        val credentialSlotId: String,
        val identitySubject: String? = null,
        val identityAccountId: String? = null,
    )

    private companion object {
        val migrationLock = Any()
        val json = Json { ignoreUnknownKeys = true }
        const val MAX_INDEX_CHARS = 2_000_000
        fun migrationFailure(cause: Exception? = null) = ProviderAuthException(
            "legacy_codex_migration_failed",
            "旧版 Codex 登录迁移未完成，原登录资料已保留，请重试；不会自动改用其他账号。",
        ).also { if (cause != null) it.initCause(cause) }
    }
}

/** Existing index is read-only; per-provider completion markers stay beside no-backup credentials. */
internal class DeviceLegacyCodexMigrationState(context: Context) : LegacyCodexMigrationState {
    private val preferences = context.applicationContext.getSharedPreferences("eta_agent_preferences", Context.MODE_PRIVATE)
    private val directory = File(context.applicationContext.noBackupFilesDir, "provider_credential_migrations")

    override fun index(): String? = preferences.getString("codex_accounts_v1", null)
    override fun detached(): Boolean = preferences.getBoolean("codex_accounts_recovery_detached", false)

    override fun completed(providerId: String): Boolean {
        val file = marker(providerId)
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return false
        return file.openRead().use { input ->
            check(input.readNBytes(COMPLETE.size + 1).contentEquals(COMPLETE)) { "Invalid migration marker" }
            true
        }
    }

    override fun markCompleted(providerId: String) {
        if (completed(providerId)) return
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create migration marker directory" }
        val file = marker(providerId)
        val output = file.startWrite()
        try {
            output.write(COMPLETE)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    private fun marker(providerId: String): AtomicFile {
        require(providerId.isNotBlank())
        val hash = MessageDigest.getInstance("SHA-256").digest(providerId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return AtomicFile(File(directory, "$hash.done"))
    }

    private companion object { val COMPLETE = "complete-v1\n".toByteArray(Charsets.US_ASCII) }
}
