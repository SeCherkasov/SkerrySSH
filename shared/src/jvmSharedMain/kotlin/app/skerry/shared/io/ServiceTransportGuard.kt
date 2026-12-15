package app.skerry.shared.io

import io.ktor.client.HttpClient
import io.ktor.client.plugins.api.SendingRequest
import io.ktor.client.plugins.api.createClientPlugin
import kotlinx.coroutines.job

/** Runs for every actual send, including requests produced by a redirect plugin. */
val ServiceTransportGuard = createClientPlugin("ServiceTransportGuard") {
    on(SendingRequest) { request, _ ->
        require(ServiceTransportPolicy.allowsHttp(request.url.buildString())) {
            "HTTPS is required outside loopback endpoints"
        }
    }
}

/** Authenticated service calls never replay credentials or request bodies to a redirect target. */
fun HttpClient.forCredentialService(): HttpClient {
    val secured = config {
        followRedirects = false
        install(ServiceTransportGuard)
    }
    // Derived clients share the engine but own a job; release it when their source is closed.
    val release = coroutineContext.job.invokeOnCompletion { secured.close() }
    secured.coroutineContext.job.invokeOnCompletion { release.dispose() }
    return secured
}
