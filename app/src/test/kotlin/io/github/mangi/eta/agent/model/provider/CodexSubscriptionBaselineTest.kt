package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.auth.CodexOAuthFixture
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.provider.ProviderConnectionProfile
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Test

class CodexSubscriptionBaselineTest {
    @Test
    fun safeQuotaRejectionCanUseAnEnabledBackupBeforeTheStreamStarts() {
        val fixture = CodexSubscriptionTestFixture()
        val attempts = mutableListOf<String?>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            attempts += chain.request().header("ChatGPT-Account-Id")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (attempts.size == 1) 429 else 200).message("fixture")
                .body("{\"error\":{\"type\":\"usage_limit_reached\"}}".toResponseBody()).build()
        }.build()
        val status = AuthorizedProviderHttp.execute(
            client, "fixture", ProviderAuthModes.OPENAI_CHATGPT,
            Request.Builder().url(ProviderConnectionProfile.OPENAI_CODEX.inferenceUrl).post("{}".toRequestBody()).build(),
            AgentRunController(),
            subscriptions = fixture.repository,
        ) { it.code }
        assertEquals("额度不足时应在响应流开始前选择启用的备用", 200, status)
        assertEquals(listOf("first", "backup"), attempts)
    }
}
