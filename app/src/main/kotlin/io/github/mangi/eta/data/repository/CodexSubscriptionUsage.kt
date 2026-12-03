package io.github.mangi.eta.data.repository

import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.model.provider.AuthorizedProviderHttp
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.provider.ProviderConnectionProfile
import okhttp3.Request
import org.json.JSONObject

internal data class CodexQuotaWindow(val seconds: Long?, val remaining: Double?, val resetAt: Long?)
internal data class CodexSubscriptionUsage(val windows: List<CodexQuotaWindow>, val updatedAt: Long, val plan: String?) {
    fun blockedUntil(now: Long): Long? = windows.filter { it.remaining == 0.0 && (it.resetAt == null || it.resetAt > now) }
        .maxOfOrNull { it.resetAt ?: Long.MAX_VALUE }
}

/** Passive per-account quota lookup; never selects an account or consumes reset credits. */
internal object CodexSubscriptionUsageReader {
    fun parse(body: JSONObject, timestamp: Long): CodexSubscriptionUsage {
        val limits = body.optJSONObject("rate_limit")
        val windows = listOf("primary_window", "secondary_window").mapNotNull { key ->
            limits?.optJSONObject(key)?.let { window ->
                val used = if (window.has("used_percent") && !window.isNull("used_percent")) window.optDouble("used_percent") else Double.NaN
                CodexQuotaWindow(window.optLong("limit_window_seconds").takeIf { it > 0 },
                    used.takeIf { it.isFinite() && it in 0.0..100.0 }?.let { 100.0 - it },
                    window.optLong("reset_at").takeIf { it > 0 && it <= Long.MAX_VALUE / 1000 }?.times(1000))
            }
        }
        return CodexSubscriptionUsage(windows, timestamp, body.optString("plan_type").takeIf(String::isNotBlank))
    }

    fun refresh(providerId: String, accountId: String, controller: AgentRunController): CodexSubscriptionUsage {
        val repository = ProviderCredentialRepository.codexSubscriptions()
        val binding = repository.binding(providerId, accountId)
        val request = Request.Builder().url(requireNotNull(ProviderConnectionProfile.OPENAI_CODEX.usageUrl)).get().build()
        val usage = AuthorizedProviderHttp.execute(AgentHttpClient.client, providerId, ProviderAuthModes.OPENAI_CHATGPT,
            request, controller, credentialBinding = binding) { response ->
            check(response.isSuccessful) { "额度读取失败（HTTP ${response.code}）" }
            val source = response.body.source()
            require(!source.request(262145)) { "额度响应过大" }
            parse(JSONObject(source.readUtf8()), System.currentTimeMillis())
        }
        controller.throwIfCancelled()
        repository.updateUsage(providerId, accountId, usage.blockedUntil(System.currentTimeMillis()))
        return usage
    }
}
