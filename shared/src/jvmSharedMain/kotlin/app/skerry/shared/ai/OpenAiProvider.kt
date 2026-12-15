package app.skerry.shared.ai

import app.skerry.shared.io.ServiceTransportPolicy
import app.skerry.shared.io.forCredentialService
import app.skerry.shared.io.ResponseSizeLimit
import app.skerry.shared.io.readAtMost
import app.skerry.shared.io.responseTooLarge
import app.skerry.shared.io.untrustedHttpClient
import app.skerry.shared.terminal.isSafeTerminalInputChar
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * JVM [AiProvider] for an OpenAI-compatible chat-completions API (desktop + Android), on Ktor.
 * BYOK: the key only goes into this request's `Authorization` header and is never logged.
 *
 * Real SSE streaming: the request sends `stream=true`, the response is read line by line from
 * the channel, and each model delta is emitted as a separate [AiDelta] as it's generated. The
 * HTTP status is checked before reading the body; SSE control lines (`:` comments, blank, `[DONE]`)
 * are skipped.
 *
 * Parsing assumption: each `data:` frame is a self-contained compact JSON object (as OpenAI sends).
 * Multi-line `data:` fields per the SSE spec (joined by `\n` until a blank line) are NOT supported —
 * an OpenAI-compatible endpoint that splits one chunk across multiple `data:` lines yields PROTOCOL.
 */
class OpenAiProvider private constructor(
    private val config: OpenAiConfig,
    http: HttpClient,
    private val ownsHttp: Boolean,
    /** Catalog-only client (never follows redirects, see [listModels]); falls back to the shared one. */
    catalogHttp: HttpClient? = null,
) : AiProvider {

    private val sourceHttp = http
    private val sourceCatalogHttp = catalogHttp
    private val http = http.forCredentialService()
    private val catalogHttp = catalogHttp?.forCredentialService()

    /** Shared (external) HttpClient — [close] does NOT close it; the caller owns the client. */
    constructor(config: OpenAiConfig, http: HttpClient, catalogHttp: HttpClient? = null) :
        this(config, http, ownsHttp = false, catalogHttp = catalogHttp)

    /** Creates and owns its own client — [close] closes it, catalog client included. */
    constructor(config: OpenAiConfig) : this(config, defaultHttpClient(), ownsHttp = true, catalogHttp = catalogHttpClient())

    override fun chat(request: AiChatRequest): Flow<AiDelta> = flow {
        validateEndpoint()
        val wire = ChatReqWire(
            model = request.model,
            messages = request.messages.map { MsgWire(it.role.wire, it.content) },
            temperature = request.temperature,
            maxTokens = request.maxOutputTokens,
            stream = true,
        )
        val statement = http.preparePost("${config.baseUrl}/chat/completions") {
            header(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(ChatReqWire.serializer(), wire))
        }
        try {
            // emit() inside the execute block is safe as long as the block runs on the calling coroutine.
            // On JVM that's the Ktor <4.0 default (without io.ktor.client.statement.useEngineDispatcher).
            // Ktor 4.0 makes dispatcher switching the default — streaming here will then need channelFlow.
            statement.execute { response ->
                if (!response.status.isSuccess()) throw errorFor(response.status)
                val channel = response.bodyAsChannel()
                var complete = false
                while (true) {
                    val line = channel.readLine() ?: break
                    val frame = streamFrame(line) ?: continue
                    if (frame.delta.isNotEmpty()) emit(AiDelta(frame.delta))
                    if (frame.final) complete = true
                }
                // A connection dropped mid-answer also ends the body; without the end marker the
                // user would take a cut-off answer for a whole one.
                if (!complete) throw AiException(AiException.Kind.NETWORK, "AI stream ended before the answer did")
            }
        } catch (e: CancellationException) {
            throw e // coroutine cancellation is not a provider failure — never swallow or rewrap it
        } catch (e: AiException) {
            throw e
        } catch (e: Exception) {
            // An answer past the client's size cap is the endpoint's fault, not the network's.
            e.responseTooLarge()?.let { throw AiException(AiException.Kind.PROTOCOL, "AI response exceeds ${it.limit} bytes", e) }
            // Not just IOException: an engine can throw a non-IO exception for a bad host (CIO's
            // UnresolvedAddressException) — any other failure is also NETWORK (mirrors KtorSyncClient.request).
            throw AiException(AiException.Kind.NETWORK, "AI request failed: ${e.message}", e)
        }
    }

    /** One SSE frame of the answer: its text, and whether it marks the end of the stream. */
    private class StreamFrame(val delta: String, val final: Boolean)

    /**
     * Reads one SSE line. Returns `null` for control lines (`:` comments/keep-alive, blank,
     * non-`data:`). `[DONE]` and a frame carrying a `finish_reason` are the end of the answer.
     * Throws [AiException.Kind.PROTOCOL] on an invalid JSON frame and on an error frame — providers
     * report a failure that happens after the 200 status line inside the stream.
     */
    private fun streamFrame(line: String): StreamFrame? {
        if (!line.startsWith("data:")) return null
        val payload = line.substring("data:".length).trim()
        if (payload.isEmpty()) return null
        if (payload == "[DONE]") return StreamFrame("", final = true)
        val chunk = try {
            json.decodeFromString(ChatChunkWire.serializer(), payload)
        } catch (e: Exception) {
            throw AiException(AiException.Kind.PROTOCOL, "Malformed AI stream chunk", e)
        }
        val choice = chunk.choices.firstOrNull()
        if (chunk.error != null || choice?.finishReason == "error") {
            throw AiException(AiException.Kind.PROTOCOL, "AI provider reported an error mid-stream")
        }
        return StreamFrame(choice?.delta?.content.orEmpty(), final = choice?.finishReason != null)
    }

    /**
     * Fetches the model catalog (`GET {baseUrl}/models`) for the BYOK settings refresh button. The
     * key is only used in this request's `Authorization` header, never logged.
     *
     * The catalog request never follows redirects: this is the first authenticated `GET` in the
     * client, and Ktor's default `HttpRedirect` would replay the `Authorization` header against
     * whatever host a 3xx `Location` names — a one-way ticket for the API key to an arbitrary host.
     * A 3xx is therefore surfaced as a PROTOCOL failure.
     *
     * The body is read as a stream with a hard cap, and the catalog is trimmed (bounded size,
     * bounded id length, blanks and duplicates dropped, ids carrying control or bidi characters
     * rejected via [isSafeTerminalInputChar] — an id is drawn in the picker and saved into the
     * model field, so a RIGHT-TO-LEFT OVERRIDE would let one model read as another): the result
     * lands in a cache file and a picker list, so a broken or hostile endpoint must not be able to
     * inflate or spoof either.
     *
     * The request is issued with [prepareGet]/`execute` for the same reason [chat] is: a plain
     * `get()` hands back a response whose body is already in memory, so a cap applied after that
     * point bounds only what is kept, not what was read.
     */
    override suspend fun listModels(): List<String> {
        validateEndpoint()
        val client = catalogHttp ?: sharedNoRedirect
        val statement = client.prepareGet("${config.baseUrl}/models") {
            header(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
        }
        val body = try {
            statement.execute { response ->
                if (!response.status.isSuccess()) throw errorFor(response.status)
                readCapped(response.bodyAsChannel())
            }
        } catch (e: CancellationException) {
            throw e // coroutine cancellation is not a provider failure — never swallow or rewrap it
        } catch (e: AiException) {
            throw e
        } catch (e: Exception) {
            e.responseTooLarge()?.let { throw AiException(AiException.Kind.PROTOCOL, "Model catalog response exceeds ${it.limit} bytes", e) }
            // Same ladder as chat(): a typo'd host raises UnresolvedAddressException, which is not
            // an IOException — without this the UI would call a plain network failure "unknown".
            throw AiException(AiException.Kind.NETWORK, "Model catalog request failed: ${e.message}", e)
        }
        return try {
            json.decodeFromString(ModelsWire.serializer(), body).data
                .asSequence()
                .map { it.id.trim() } // trimmed here, or the desktop cache (FilePrefs trims on read) would return duplicates
                .filter { it.isNotEmpty() && it.length <= MAX_MODEL_ID_LENGTH && it.all(::isSafeTerminalInputChar) }
                .distinct()
                .take(MAX_CATALOG_SIZE)
                .toList()
        } catch (e: Exception) {
            throw AiException(AiException.Kind.PROTOCOL, "Malformed model catalog", e)
        }
    }

    /**
     * Reads at most [MAX_CATALOG_BYTES] from [channel] and fails if the endpoint has more to say.
     * Reading stops at the cap: the connection is dropped by the caller's `execute` block and the
     * rest of the body is never pulled.
     */
    private suspend fun readCapped(channel: ByteReadChannel): String =
        channel.readAtMost(MAX_CATALOG_BYTES)?.decodeToString()
            ?: throw AiException(AiException.Kind.PROTOCOL, "Model catalog response exceeds $MAX_CATALOG_BYTES bytes")

    override suspend fun close() {
        http.close()
        catalogHttp?.close()
        if (ownsHttp) {
            sourceHttp.close()
            sourceCatalogHttp?.close()
        }
    }

    private fun validateEndpoint() {
        if (!ServiceTransportPolicy.allowsHttp(config.baseUrl)) {
            throw AiException(AiException.Kind.INVALID_REQUEST, "HTTPS is required outside loopback endpoints")
        }
    }

    private fun errorFor(status: HttpStatusCode): AiException = when (status.value) {
        // Redirects are not followed (see listModels) — an authenticated GET must never be replayed
        // against whatever host a 3xx Location names.
        in 300..399 -> AiException(AiException.Kind.PROTOCOL, "AI provider redirected the request ($status)")
        401, 403 -> AiException(AiException.Kind.UNAUTHORIZED, "AI provider rejected the API key ($status)")
        429 -> AiException(AiException.Kind.RATE_LIMITED, "AI provider rate limit ($status)")
        400, 404, 422 -> AiException(AiException.Kind.INVALID_REQUEST, "AI provider rejected the request ($status)")
        else -> AiException(AiException.Kind.PROTOCOL, "AI provider error ($status)")
    }

    companion object {
        /** Provider over a shared process-wide HttpClient (the engine isn't recreated per request). */
        fun pooled(config: OpenAiConfig): OpenAiProvider = OpenAiProvider(config, shared)

        /**
         * Catalog-only client with redirects disabled: the model catalog is the one authenticated
         * `GET` in the client, so it must not follow a 3xx to another host with the `Authorization`
         * header attached (see [listModels]). Shared alongside [shared] for the pooled provider;
         * an owning provider gets its own via [catalogHttpClient] and closes it.
         */
        private val sharedNoRedirect: HttpClient by lazy { catalogHttpClient() }

        internal fun catalogHttpClient(): HttpClient = untrustedHttpClient {
            followRedirects = false
            capResponses()
        }

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
        private val shared: HttpClient by lazy { defaultHttpClient() }
        internal fun defaultHttpClient(): HttpClient = untrustedHttpClient { capResponses() }

        /**
         * The endpoint is user-configured and may be broken or hostile: without a cap a streamed
         * answer (read line by line, a line itself unbounded) could grow until the app runs out of
         * memory. A real answer is a few hundred KiB at most.
         */
        private fun HttpClientConfig<*>.capResponses() {
            install(ResponseSizeLimit) { maxBytes = MAX_RESPONSE_BYTES }
        }

        /** Hard caps for the model catalog: the endpoint is remote and possibly broken or hostile. */
        const val MAX_CATALOG_SIZE = 2000
        const val MAX_MODEL_ID_LENGTH = 200
        const val MAX_CATALOG_BYTES = 1_048_576 // 1 MiB
        const val MAX_RESPONSE_BYTES = 16L * 1024 * 1024
    }
}

@Serializable
private data class ChatReqWire(
    val model: String,
    val messages: List<MsgWire>,
    val temperature: Double? = null,
    @SerialName("max_tokens") val maxTokens: Int? = null,
    val stream: Boolean = false,
)

@Serializable
private data class MsgWire(val role: String, val content: String)

/** One SSE streaming frame: `choices[].delta.content` carries the next chunk of text. */
@Serializable
private data class ChatChunkWire(
    val choices: List<ChunkChoiceWire> = emptyList(),
    // Only its presence matters: the provider's own text is not shown.
    val error: JsonElement? = null,
)

@Serializable
private data class ChunkChoiceWire(
    val delta: DeltaWire? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
private data class DeltaWire(val content: String? = null)

/** `GET /models` response: `{"data":[{"id":"…"},…]}`. */
@Serializable
private data class ModelsWire(val data: List<ModelWire> = emptyList())

@Serializable
private data class ModelWire(val id: String)
