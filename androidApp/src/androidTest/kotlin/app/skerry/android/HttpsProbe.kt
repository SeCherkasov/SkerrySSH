package app.skerry.android

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import app.skerry.shared.ai.AiChatRequest
import app.skerry.shared.ai.AiException
import app.skerry.shared.ai.AiMessage
import app.skerry.shared.ai.AiRole
import app.skerry.shared.ai.OpenAiConfig
import app.skerry.shared.ai.OpenAiProvider
import app.skerry.shared.sync.KtorSyncClient
import app.skerry.shared.sync.SyncException
import app.skerry.shared.sync.SyncSession
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.runBlocking

/** Run by https_probe.py with a fresh CA and two local endpoints on an isolated emulator. */
class HttpsProbe : Instrumentation() {
    private lateinit var ports: Bundle

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        ports = arguments
        start()
    }

    override fun onStart() {
        val result = runCatching {
            check(targetContext.packageName == "app.skerry.tlsprobe")
            val trusted = checkNotNull(ports.getString("trusted")).toInt()
            val unknown = checkNotNull(ports.getString("unknown")).toInt()
            runBlocking {
                exercise("https://127.0.0.1:$trusted", null)
                exercise("https://localhost:$trusted", SSLPeerUnverifiedException::class.java)
                exercise("https://127.0.0.1:$unknown", SSLHandshakeException::class.java)
            }
        }
        val report = Bundle()
        report.putString("probe", result.exceptionOrNull()?.stackTraceToString()?.take(3000) ?: "PASS")
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
    }

    private suspend fun exercise(endpoint: String, expected: Class<out Exception>?) {
        val sync = KtorSyncClient(endpoint)
        val ai = OpenAiProvider(OpenAiConfig("fixture", baseUrl = endpoint))
        try {
            check(sync.ping() == (expected == null))
            verify(expected) {
                val page = sync.pull(SyncSession("example", "fixture", "fixture"), 0)
                check(page.cursor == 7L && page.records.isEmpty())
            }
            verify(expected) { check(ai.listModels() == listOf("local")) }
            verify(expected) {
                val request = AiChatRequest("local", listOf(AiMessage(AiRole.USER, "fixture")))
                check(ai.chat(request).single().text == "ok")
            }
        } finally {
            sync.close()
            ai.close()
        }
    }

    private suspend fun verify(expected: Class<out Exception>?, request: suspend () -> Unit) {
        if (expected == null) return request()
        val failure = try {
            request()
            error("Invalid TLS identity was accepted")
        } catch (e: SyncException) {
            check(e.kind == SyncException.Kind.NETWORK)
            e
        } catch (e: AiException) {
            check(e.kind == AiException.Kind.NETWORK)
            e
        }
        check(generateSequence<Throwable>(failure) { it.cause }.any(expected::isInstance)) {
            "Expected ${expected.simpleName}, received $failure"
        }
    }
}
