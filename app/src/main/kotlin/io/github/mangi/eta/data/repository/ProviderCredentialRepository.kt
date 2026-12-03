package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.auth.EncryptedProviderCredentialStorage
import io.github.mangi.eta.agent.auth.LegacyCodexCredentialMigration
import io.github.mangi.eta.agent.auth.DeviceLegacyCodexMigrationState
import io.github.mangi.eta.agent.auth.LiveProviderOAuthClient
import io.github.mangi.eta.agent.auth.ProviderAccountSummary
import io.github.mangi.eta.agent.auth.ProviderAuthException
import io.github.mangi.eta.agent.auth.ProviderCredentialSessions
import io.github.mangi.eta.agent.auth.ProviderCredentialBinding
import io.github.mangi.eta.agent.auth.ProviderLoginPrompt
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.model.ProviderAuthModes

/** 仅由 Eta 主进程初始化和访问；调用方在 I/O 线程执行，不将返回的令牌写入配置。 */
internal object ProviderCredentialRepository {
    @Volatile private var sessions: ProviderCredentialSessions? = null
    private var subscriptions: CodexSubscriptionRepository? = null

    @Synchronized
    fun init(context: Context) {
        if (sessions != null) return
        val storage = LegacyCodexCredentialMigration(
            EncryptedProviderCredentialStorage(context), DeviceLegacyCodexMigrationState(context), migrateOnRead = false,
        )
        sessions = ProviderCredentialSessions(storage, LiveProviderOAuthClient())
        subscriptions = CodexSubscriptionRepository(requireNotNull(sessions), DeviceCodexSubscriptionStore(context))
    }

    fun account(providerId: String, authMode: String): ProviderAccountSummary? {
        if (authMode == ProviderAuthModes.OPENAI_CHATGPT) return codexSubscriptions().account(providerId)
        return sessions().account(providerId, authMode)
    }

    fun binding(providerId: String, authMode: String): ProviderCredentialBinding {
        if (authMode == ProviderAuthModes.OPENAI_CHATGPT) return codexSubscriptions().binding(providerId)
        return sessions().binding(providerId, authMode)
    }

    fun isCurrent(binding: ProviderCredentialBinding): Boolean {
        return sessions().isCurrent(binding)
    }

    fun login(providerId: String, authMode: String, controller: AgentRunController,
        onPrompt: (ProviderLoginPrompt) -> Unit): ProviderAccountSummary =
        if (authMode == ProviderAuthModes.OPENAI_CHATGPT) codexSubscriptions().login(providerId, controller, onPrompt)
        else sessions().login(providerId, authMode, controller, onPrompt)

    fun accessToken(providerId: String, authMode: String, controller: AgentRunController,
        rejectedAccessToken: String? = null): String {
        if (authMode == ProviderAuthModes.OPENAI_CHATGPT) return sessions().accessToken(binding(providerId, authMode), controller, rejectedAccessToken)
        return sessions().accessToken(providerId, authMode, controller, rejectedAccessToken)
    }

    fun disconnect(providerId: String, authMode: String, controller: AgentRunController): Boolean? {
        if (authMode == ProviderAuthModes.OPENAI_CHATGPT) {
            val id = codexSubscriptions().views(providerId).firstOrNull { it.current }?.accountId ?: return true
            return codexSubscriptions().remove(providerId, id, controller)
        }
        return sessions().disconnect(providerId, authMode, controller)
    }

    fun forget(providerId: String) {
        codexSubscriptions().forget(providerId)
    }

    fun codexSubscriptions(): CodexSubscriptionRepository = subscriptions
        ?: throw ProviderAuthException("oauth_not_initialized", "登录服务尚未就绪，请重新打开 Eta")

    fun accessToken(binding: ProviderCredentialBinding, controller: AgentRunController, rejected: String? = null): String =
        sessions().accessToken(binding, controller, rejected)

    private fun sessions(): ProviderCredentialSessions = sessions
        ?: throw ProviderAuthException(
            "oauth_not_initialized",
            AppStrings.get(
                R.string.repo_err_auth_service_not_ready,
                "登录服务尚未就绪，请重新打开 Eta",
            ),
        )
}
