package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.auth.CodexOAuth
import io.github.mangi.eta.agent.auth.ProviderAuthException
import io.github.mangi.eta.agent.auth.ProviderCredentialBinding
import io.github.mangi.eta.data.repository.CodexSubscriptionRepository
import io.github.mangi.eta.data.provider.ProviderConnectionProfile
import io.github.mangi.eta.data.repository.ProviderCredentialRepository
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal class ProviderRequestCredentialSelection {
    var binding: ProviderCredentialBinding? = null
}

/** 凭据仅在请求发送前解析；401 恢复止于响应头，不重放已经开始的模型流。 */
internal object AuthorizedProviderHttp {
    fun <T> execute(
        client: OkHttpClient,
        providerId: String,
        authMode: String,
        request: Request,
        controller: AgentRunController,
        accessToken: ((String, String, AgentRunController, String?) -> String)? = null,
        credentialBinding: ProviderCredentialBinding? = null,
        subscriptions: CodexSubscriptionRepository? = null,
        requestSelection: ProviderRequestCredentialSelection? = null,
        consume: (Response) -> T,
    ): T {
        val profile = ProviderConnectionProfile.forAuthMode(authMode)
        profile?.requireRequestTarget(request.url)
        val httpClient = if (profile == null) client else client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
        var rejectedToken: String? = null
        var refreshed = false
        val codex = subscriptions ?: if (accessToken == null && profile == ProviderConnectionProfile.OPENAI_CODEX)
            ProviderCredentialRepository.codexSubscriptions() else null
        var selected = credentialBinding ?: requestSelection?.binding ?: if (codex != null) null else if (accessToken == null && profile != null)
            ProviderCredentialRepository.binding(providerId, authMode) else null
        val attempted = mutableSetOf<String>()
        val switchAllowed = credentialBinding == null && profile == ProviderConnectionProfile.OPENAI_CODEX &&
            request.url.toString() == profile.inferenceUrl && request.method == "POST"
        if (codex != null) {
            selected = codex.openRequest(providerId, selected, allowDisabled = credentialBinding != null || requestSelection?.binding != null)
            requestSelection?.binding = selected
        }
        try { while (true) {
            controller.throwIfCancelled()
            selected?.let { attempted += it.credentialSlotId }
            val token = try {
                profile?.let { if (codex != null) codex.accessToken(requireNotNull(selected), controller, rejectedToken)
                    else accessToken?.invoke(providerId, authMode, controller, rejectedToken)
                    ?: ProviderCredentialRepository.accessToken(requireNotNull(selected), controller, rejectedToken) }
            } catch (failure: ProviderAuthException) {
                if (failure.code !in setOf("oauth_session_expired", "oauth_login_required") || !switchAllowed || codex == null) throw failure
                val old = requireNotNull(selected)
                val replacement = codex.reject(old, Long.MAX_VALUE, attempted) ?: throw failure
                codex.closeRequest(old)
                selected = null
                selected = codex.openRequest(providerId, replacement)
                requestSelection?.binding = selected
                rejectedToken = null; refreshed = false
                continue
            }
            val authorized = if (token == null) request else request.newBuilder()
                .header("Authorization", "Bearer $token")
                .apply {
                    if (profile == ProviderConnectionProfile.OPENAI_CODEX) {
                        header("ChatGPT-Account-Id", CodexOAuth.accountId(token))
                    }
                }
                .build()
            val call = httpClient.newCall(authorized)
            val binding = controller.register(call::cancel)
            try {
                controller.throwIfCancelled()
                call.execute().use { response ->
                    controller.throwIfCancelled()
                    if (profile != null && response.code == 401 && !refreshed) {
                        rejectedToken = token
                        refreshed = true
                    } else if (response.code in setOf(429, 401) && switchAllowed && codex != null) {
                        val old = requireNotNull(selected)
                        val replacement = codex.reject(old, if (response.code == 401) Long.MAX_VALUE else unavailableUntil(response), attempted)
                        if (replacement == null) return consume(response)
                        codex.closeRequest(old)
                        selected = null
                        selected = codex.openRequest(providerId, replacement)
                        requestSelection?.binding = selected
                        rejectedToken = null; refreshed = false
                    } else {
                        if (profile != null && response.code == 401) {
                            val failure = AgentModelFailure.http(response.code, response.peekBody(16_384).string())
                            if (failure.code != "HTTP_401") throw failure
                            throw AgentModelFailure(
                                "OAUTH_UNAUTHORIZED", false, "订阅登录已失效，请重新登录服务商账户。",
                            )
                        }
                        return consume(response)
                    }
                }
            } catch (failure: Throwable) {
                controller.throwIfCancelled()
                throw failure
            } finally {
                binding.close()
            }
        } } finally { selected?.let { codex?.closeRequest(it) } }
    }

    private fun unavailableUntil(response: Response): Long {
        val now = System.currentTimeMillis()
        val seconds = response.header("Retry-After")?.toLongOrNull()?.takeIf { it >= 0 }
        if (seconds != null) return now + seconds.coerceAtMost(604800) * 1000
        val error = runCatching { org.json.JSONObject(response.peekBody(16_384).string()).optJSONObject("error") }.getOrNull()
        val resetsAt = error?.optLong("resets_at")?.takeIf { it > now / 1000 }
        if (resetsAt != null) return resetsAt * 1000
        val resetsIn = error?.optLong("resets_in_seconds")?.takeIf { it > 0 }
        if (resetsIn != null) return now + resetsIn.coerceAtMost(604800) * 1000
        // No server reset time: keep this account unavailable until explicit quota refresh/re-login.
        return Long.MAX_VALUE
    }
}
