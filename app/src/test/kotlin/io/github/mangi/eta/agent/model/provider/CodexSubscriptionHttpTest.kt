package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.provider.ProviderConnectionProfile
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class CodexSubscriptionHttpTest {
    @Test fun networkRetryKeepsTheSameLogicalRequestAccountAfterPreferenceChanges() {
        val f = CodexSubscriptionTestFixture()
        val selected = ProviderRequestCredentialSelection()
        val sent = mutableListOf<String?>()
        val client = client { request -> sent += request.header("ChatGPT-Account-Id"); response(request, 200) }
        val request = Request.Builder().url(ProviderConnectionProfile.OPENAI_CODEX.inferenceUrl).post("{}".toRequestBody()).build()
        assertThrows(java.io.IOException::class.java) {
            AuthorizedProviderHttp.execute(client, "fixture", ProviderAuthModes.OPENAI_CHATGPT, request, AgentRunController(),
                subscriptions = f.repository, requestSelection = selected) { throw java.io.IOException("fixture") }
        }
        f.repository.prefer("fixture", "backup")
        f.repository.enable("fixture", "first", false)
        AuthorizedProviderHttp.execute(client, "fixture", ProviderAuthModes.OPENAI_CHATGPT, request, AgentRunController(),
            subscriptions = f.repository, requestSelection = selected) { it.code }
        assertEquals(listOf("first", "first"), sent)
        assertEquals("backup", f.repository.views("fixture").first { it.current }.accountId)
    }
    @Test fun automaticSwitchStopsWhenEveryEnabledAccountWasTried() {
        val f = CodexSubscriptionTestFixture()
        val sent = mutableListOf<String?>()
        val client = client { request -> sent += request.header("ChatGPT-Account-Id"); response(request, 429) }
        assertEquals(429, execute(f, client) { it.code })
        assertEquals(listOf("first", "backup"), sent)
        assertTrue(f.repository.views("fixture").none { it.inFlight })
    }

    @Test fun automaticSwitchOffKeepsTheOriginalRejectionAndDoesNotSendBackup() {
        val f = CodexSubscriptionTestFixture(auto = false)
        var calls = 0
        val client = client { request -> calls++; response(request, 429) }
        assertEquals(429, execute(f, client) { it.code })
        assertEquals(1, calls)
    }

    @Test fun changingPreferenceDuring401RefreshDoesNotReplaceTheBoundAccount() {
        val f = CodexSubscriptionTestFixture()
        val sent = mutableListOf<String?>()
        val client = client { request ->
            sent += request.header("ChatGPT-Account-Id")
            if (sent.size == 1) { f.repository.prefer("fixture", "backup"); response(request, 401) }
            else response(request, 200)
        }
        assertEquals(200, execute(f, client) { it.code })
        assertEquals(listOf("first", "first"), sent)
        assertEquals(1, f.refreshes)
    }

    @Test fun failedConsumeNeverReplaysEvenWhenAnotherAccountIsAvailable() {
        val f = CodexSubscriptionTestFixture()
        var calls = 0
        val client = client { request -> calls++; response(request, 200) }
        assertThrows(java.io.IOException::class.java) {
            execute(f, client) { throw java.io.IOException("stream-fixture") }
        }
        assertEquals(1, calls)
        assertTrue(f.repository.views("fixture").none { it.inFlight })
    }

    @Test fun explicitlyBoundQuotaRequestNeverSwitchesToAnotherAccount() {
        val f = CodexSubscriptionTestFixture()
        val sent = mutableListOf<String?>()
        val client = client { request -> sent += request.header("ChatGPT-Account-Id"); response(request, 429) }
        val fixed = f.repository.binding("fixture", "disabled")
        val status = AuthorizedProviderHttp.execute(client, "fixture", ProviderAuthModes.OPENAI_CHATGPT,
            Request.Builder().url(requireNotNull(ProviderConnectionProfile.OPENAI_CODEX.usageUrl)).get().build(),
            AgentRunController(), credentialBinding = fixed, subscriptions = f.repository) { it.code }
        assertEquals(429, status)
        assertEquals(listOf("disabled"), sent)
    }

    @Test fun aNonQuotaServerFailureKeepsOriginalErrorAndAccount() {
        val f = CodexSubscriptionTestFixture()
        var calls = 0
        assertEquals(503, execute(f, client { request -> calls++; response(request, 503) }) { it.code })
        assertEquals(1, calls)
        assertNull(f.repository.views("fixture").first().unavailableUntil)
    }

    private fun <T> execute(f: CodexSubscriptionTestFixture, client: OkHttpClient, consume: (Response) -> T) =
        AuthorizedProviderHttp.execute(client, "fixture", ProviderAuthModes.OPENAI_CHATGPT,
            Request.Builder().url(ProviderConnectionProfile.OPENAI_CODEX.inferenceUrl).post("{}".toRequestBody()).build(),
            AgentRunController(), subscriptions = f.repository, consume = consume)

    private fun client(answer: (Request) -> Response) = OkHttpClient.Builder().addInterceptor { answer(it.request()) }.build()
    private fun response(request: Request, code: Int) = Response.Builder().request(request).code(code)
        .protocol(Protocol.HTTP_1_1).message("fixture").header("Retry-After", "10")
        .body("{\"error\":{\"type\":\"usage_limit_reached\"}}".toResponseBody()).build()
}
