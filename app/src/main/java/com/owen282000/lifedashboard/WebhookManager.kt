package com.owen282000.lifedashboard

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.coroutines.executeAsync
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.X509TrustManager
import kotlin.math.pow

/** The request for the source URL of Receive (issue #62): the same payload with the `writeback` block in it. */
data class SourcePost(val url: String, val payload: String)

/**
 * What a destination answered. Read up to the protocol's size cap: [oversized] says the body
 * was cut off there, in which case [body] is empty.
 */
class SourceResponse(
    val body: ByteArray,
    /** The X-Signature header of the response, or null when it had none. */
    val signature: String?,
    /** The X-Signature the app put on the request, which the response must name in in_reply_to. */
    val requestSignature: String?,
    val oversized: Boolean
)

/** The outcome of a delivery: success is the Result itself; this carries what the source URL said, if asked. */
data class WebhookOutcome(
    val sourceResponse: SourceResponse? = null,
    /**
     * The URLs that did not take this payload although another one did. Delivery counts it as
     * done all the same, so nothing is queued for them (P2-13); this is what makes it visible.
     */
    val missedUrls: List<String> = emptyList(),
    /** How many URLs the payload went to. */
    val urlCount: Int = 1
)

/**
 * The failure of a delivery that every webhook refused because of the payload itself, see
 * [WebhookSupport.refusesPayload]. The outbox drain skips such a payload instead of stopping
 * behind it (see [PendingDrainer]).
 */
class PayloadRefusedException(val statusCode: Int, message: String) : IOException(message)

/**
 * A custom header that cannot be sent, found before the request was built (see
 * [WebhookSupport.headerProblem]). Not retried: it fails the same way until the header is
 * fixed, and it is a setting to correct, not a server that is unreachable.
 */
class InvalidHeaderException(val problem: WebhookSupport.HeaderProblem) : IllegalArgumentException(problem.message)

/**
 * A delivery the receiver took, with an answer the app does not accept (see
 * [TestPing.answerProblem]). Not retried: the same request gets the same answer.
 */
class AnswerRefusedException(message: String) : IOException(message)

class WebhookManager(
    /** Where the payload goes, each destination signed with its own secret and sent its own headers. */
    private val destinations: List<Destination>,
    private val context: Context? = null,
    private val dataType: String? = null,
    private val recordCount: Int? = null,
    private val logType: LogType = LogType.HEALTH_CONNECT,
    /**
     * The one URL that gets the `writeback` block and whose response is handed back. Every
     * other URL gets the plain payload, and nothing its response offers is ever used.
     */
    private val source: SourcePost? = null,
    /**
     * False for the heartbeat of Receive: a request that carries no records is not a delivery,
     * so a successful one writes no log row and counts nowhere; a failed one is still logged,
     * because that is where the user looks when Receive stops.
     */
    private val logSuccess: Boolean = true,
    /** Replaces the user's "Allow plain HTTP" setting when set; for tests against a local http:// server. */
    private val allowHttpOverride: Boolean? = null,
    /**
     * Whether a delivery counts in the lifetime statistics; like [logSuccess] unless set. A
     * backfill counts its chunks there but writes one row for the whole run (P2-14).
     */
    private val countSuccess: Boolean = logSuccess,
    /** Google's Apps Script hosts; a test replaces them with local servers. */
    private val appsScriptRule: WebhookSupport.AppsScriptRule = WebhookSupport.AppsScriptRule.GOOGLE,
    /** Trust per webhook host (issue #160) when set; otherwise read from the settings. For tests. */
    private val serverTrustOverride: Map<String, ServerTrust>? = null,
    /** Builds the trust manager of one host; a test passes one with its own CA store. */
    private val trustManagerFor: (ServerTrust?) -> X509TrustManager = { WebhookTrust.trustManager(it) },
    /** Writes a log row and the lifetime count; a test passes one that throws. */
    private val logRecorder: ((WebhookLog, Boolean) -> Unit)? = null,
    /**
     * The test ping's check of the answer. When set, the answer of every destination that has
     * a secret is read, up to the protocol's size cap, and handed over; a message back fails
     * the delivery to that destination with it. Without a secret there is nothing to check an
     * answer with, so it is not read.
     */
    private val answerCheck: ((Destination, SourceResponse) -> String?)? = null,
    /** Where the integration has answered before, when set; otherwise read from the settings. For tests. */
    private val integrationMemoryOverride: IntegrationMemory? = null
) {

    /** The client and the client certificate's key managers, built once per post. */
    private class Clients(val base: OkHttpClient, val keyManagers: Array<KeyManager>?)

    /**
     * Built per post, on the IO dispatcher: presenting a client certificate means loading it
     * from KeyChain, which blocks and must not run on the main thread.
     */
    private fun buildClient(): Clients {
        val builder = baseClientBuilder()
        val alias = context?.let { PreferencesManager(it).clientCertAlias() }
        var keyManagers: Array<KeyManager>? = null
        if (context != null && alias != null) {
            val setup = ClientCertSupport.sslSetup(context, alias)
            builder.sslSocketFactory(setup.socketFactory, setup.trustManager)
            keyManagers = setup.keyManagers
        }
        return Clients(builder.build(), keyManagers)
    }

    private val serverTrust: Map<String, ServerTrust> by lazy {
        serverTrustOverride ?: context?.let { PreferencesManager(it).serverTrust() } ?: emptyMap()
    }

    /**
     * The client for one URL: the shared one, or one with the trust the user set for its host,
     * the client certificate still presented. Shares the pool and dispatcher of the shared one.
     */
    private fun clientFor(clients: Clients, url: String): OkHttpClient {
        val trust = WebhookTrust.hostKey(url)?.let { serverTrust[it] }?.takeUnless { it.isDefault } ?: return clients.base
        return WebhookTrust.apply(clients.base.newBuilder(), trust, clients.keyManagers, trustManagerFor(trust)).build()
    }

    private val integrationMemory: IntegrationMemory? by lazy {
        integrationMemoryOverride ?: context?.appPreferences()?.integrationMemory
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * Posts the payload to EVERY configured webhook. The sync counts as delivered when at
     * least one webhook accepted it; per-URL outcomes are visible in the webhook logs.
     */
    suspend fun postData(jsonPayload: String): Result<WebhookOutcome> = withContext(Dispatchers.IO) {
        if (destinations.isEmpty()) {
            return@withContext Result.failure<WebhookOutcome>(
                IllegalStateException("No webhook URLs configured")
            )
        }

        // Any failure to set up the client, not only the "certificate unavailable" IOException,
        // is logged against every URL: nothing was sent, and the log is where the user looks.
        val clients = try {
            buildClient()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val timestamp = System.currentTimeMillis()
            val reason = e.message ?: e.javaClass.simpleName
            destinations.forEach { logWebhookCall(it.url, timestamp, null, false, reason, jsonPayload) }
            return@withContext Result.failure<WebhookOutcome>(e)
        }

        var anySuccess = false
        var lastFailure: Exception? = null
        var sourceResponse: SourceResponse? = null
        val failedUrls = mutableListOf<String>()

        for (destination in destinations) {
            val url = destination.url
            val isSource = source != null && url == source.url
            val result = try {
                val readResponse = isSource || (answerCheck != null && !destination.secret.isNullOrBlank())
                postToUrl(clientFor(clients, url), destination, if (isSource) source.payload else jsonPayload, readResponse)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The trust set for this host could not be set up (the CA store unreadable):
                // nothing was sent to it, and its log row says why.
                logWebhookCall(url, System.currentTimeMillis(), null, false, e.message ?: e.javaClass.simpleName, jsonPayload)
                Result.failure(e)
            }
            if (result.isSuccess) {
                anySuccess = true
                if (isSource) sourceResponse = result.getOrNull()
            } else {
                failedUrls += url
                val failure = result.exceptionOrNull() as? Exception ?: Exception("Unknown error")
                // A refusal of the payload only counts as the outcome when every URL refused
                // it: with one URL down and another refusing, the drain must wait for the one
                // that is down, like for any outage.
                if (failure !is PayloadRefusedException || lastFailure == null || lastFailure is PayloadRefusedException) {
                    lastFailure = failure
                }
            }
        }

        if (anySuccess) {
            Result.success(WebhookOutcome(sourceResponse, missedUrls = failedUrls, urlCount = destinations.size))
        } else {
            Result.failure(lastFailure ?: IOException("All webhook posts failed"))
        }
    }

    private suspend fun postToUrl(
        client: OkHttpClient,
        destination: Destination,
        jsonPayload: String,
        readResponse: Boolean
    ): Result<SourceResponse?> {
        val url = destination.url
        val timestamp = System.currentTimeMillis()

        // HTTPS by default; plain HTTP only after the user opted in for private networks.
        val allowHttp = allowHttpOverride ?: context?.let { PreferencesManager(it).allowHttpWebhooks() } ?: false
        WebhookSupport.cleartextBlockReason(url, allowHttp)?.let { reason ->
            logWebhookCall(url, timestamp, null, false, reason, jsonPayload)
            return Result.failure(IOException(reason))
        }

        // A header saved before names were checked, or one from elsewhere, would make OkHttp
        // throw while building the request. Said here, in words, for this URL alone: the other
        // destinations still go out.
        val headers = destination.headers
        WebhookSupport.headerProblem(headers)?.let { problem ->
            logWebhookCall(url, timestamp, null, false, problem.message, jsonPayload)
            return Result.failure(InvalidHeaderException(problem))
        }

        return try {
            val requestBody = jsonPayload.toRequestBody(jsonMediaType)
            val secret = destination.secret
            val requestSignature = if (!secret.isNullOrBlank()) WebhookSupport.signature(jsonPayload, secret) else null

            // The same POST for the configured URL and for a redirect on its host: OkHttp would
            // turn a 301 or 302 into a GET without the body and report that as a success.
            fun requestTo(target: String): Request {
                val requestBuilder = Request.Builder()
                    .url(target)
                    .post(requestBody)
                headers.forEach { (key, value) -> requestBuilder.header(key, value) }
                if (requestSignature != null) {
                    requestBuilder.header(WebhookSupport.SIGNATURE_HEADER, requestSignature)
                }
                return requestBuilder.build()
            }

            var lastException: Exception? = null
            var statusCode: Int? = null
            var errorMessage: String? = null
            val knownIntegration = integrationMemory?.knows(destination) == true
            for (attempt in 1..MAX_RETRIES) {
                var integrationSilent = false
                try {
                    var target = url
                    var redirects = 0
                    var appsScriptAnswer: String? = null
                    while (true) {
                        // Suspends rather than blocks: a stopped worker cancels the call itself
                        // instead of waiting out the read timeout of up to 10 seconds.
                        val next = client.newCall(requestTo(target)).executeAsync().use { response ->
                            statusCode = response.code
                            if (response.code in 300..399 && redirects < WebhookSupport.MAX_REDIRECTS) {
                                WebhookSupport.followableRedirect(target, response.header("Location"), allowHttp)
                                    ?.let { return@use it }
                            }
                            appsScriptAnswer = WebhookSupport.appsScriptAnswer(
                                target, response.code, response.header("Location"), appsScriptRule
                            )
                            if (appsScriptAnswer != null) return@use null
                            // The integration answers everything it takes, so this 2xx is
                            // Home Assistant's own, for a webhook it does not know (yet).
                            if (response.isSuccessful && knownIntegration && hasNoBody(response)) {
                                integrationSilent = true
                                errorMessage = WebhookSupport.INTEGRATION_SILENT_MESSAGE
                                lastException = IOException(errorMessage)
                                return@use null
                            }
                            if (response.isSuccessful) {
                                // Read only up to the cap; a body that is cut off is handed over
                                // as oversized rather than as a truncated document that would
                                // fail its signature anyway.
                                val sourceResponse = if (readResponse) readSourceResponse(response, requestSignature) else null
                                sourceResponse?.let { answerCheck?.invoke(destination, it) }?.let { problem ->
                                    logWebhookCall(url, timestamp, statusCode, false, problem, jsonPayload)
                                    return Result.failure(AnswerRefusedException(problem))
                                }
                                if (!knownIntegration) rememberIntegration(destination, response, sourceResponse, requestSignature)
                                val note = listOfNotNull(
                                    if (attempt > 1) "Recovered on attempt $attempt of $MAX_RETRIES" else null,
                                    if (target != url) WebhookSupport.redirectNote(target) else null
                                ).joinToString(". ").ifEmpty { null }
                                logWebhookCall(url, timestamp, statusCode, true, null, jsonPayload, note)
                                return Result.success(sourceResponse)
                            }
                            errorMessage = failureMessage(response)
                            lastException = IOException(errorMessage)
                            null
                        } ?: break
                        target = next
                        redirects++
                    }
                    // Apps Script ran doPost on the POST and parked its output elsewhere: the
                    // payload has arrived. Reading the answer cannot fail the delivery, and the
                    // POST is never repeated for it, which would run the script twice.
                    appsScriptAnswer?.let { answerUrl ->
                        val answerHost = answerUrl.toHttpUrlOrNull()?.host ?: answerUrl
                        val problem = readAppsScriptAnswer(client, answerUrl)
                        val note = listOfNotNull(
                            if (attempt > 1) "Recovered on attempt $attempt of $MAX_RETRIES" else null,
                            WebhookSupport.appsScriptNote(answerHost, problem)
                        ).joinToString(". ")
                        logWebhookCall(url, timestamp, statusCode, true, null, jsonPayload, note)
                        // Its body is the script's text, never a signed answer to read back.
                        return Result.success(null)
                    }
                    // Client errors (401, 404, ...) will not change on retry; fail fast so the
                    // sync is not delayed by pointless backoff.
                    if (!integrationSilent && !WebhookSupport.isRetryable(statusCode)) {
                        logWebhookCall(
                            url, timestamp, statusCode, false,
                            "$errorMessage (permanent error, not retried)", jsonPayload
                        )
                        val code = statusCode
                        if (code != null && WebhookSupport.refusesPayload(code)) {
                            return Result.failure(PayloadRefusedException(code, errorMessage ?: "HTTP $code"))
                        }
                        return Result.failure(lastException ?: IOException("Webhook post failed"))
                    }
                } catch (e: IOException) {
                    lastException = e
                    statusCode = null
                    errorMessage = e.message ?: e.javaClass.simpleName
                }

                if (attempt < MAX_RETRIES) {
                    // Exponential backoff between transient failures
                    val delayMs = INITIAL_RETRY_DELAY_MS * (2.0.pow(attempt - 1).toLong())
                    kotlinx.coroutines.delay(delayMs)
                }
            }

            logWebhookCall(
                url, timestamp, statusCode, false,
                "Failed after $MAX_RETRIES attempts (transient errors): $errorMessage", jsonPayload
            )
            Result.failure(lastException ?: IOException("Max retries exceeded"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            logWebhookCall(url, timestamp, null, false, e.message, jsonPayload)
            Result.failure(e)
        }
    }

    /**
     * Reads the answer an Apps Script web app parked on its answer host: a plain GET, without the
     * body, the signature or the custom headers, which stay with the URL the user entered. Null
     * when it came back with a 2xx, otherwise what went wrong, for the log note.
     */
    private suspend fun readAppsScriptAnswer(client: OkHttpClient, answerUrl: String): String? = try {
        client.newCall(Request.Builder().url(answerUrl).get().build()).executeAsync().use { response ->
            if (response.isSuccessful) null else "HTTP ${response.code}"
        }
    } catch (e: IOException) {
        e.message ?: e.javaClass.simpleName
    }

    /** Whether [response] came without a body. One that breaks off while reading had one, or was meant to. */
    private fun hasNoBody(response: okhttp3.Response): Boolean = try {
        response.body.contentLength() == 0L || response.body.source().exhausted()
    } catch (e: IOException) {
        false
    }

    /**
     * Remembers [destination] when this answer to a delivery proves that the integration took it
     * ([WriteBackPayload.isFromIntegration]). [read] is the answer when it was read already, as
     * for a ping and for Receive, which ask for the signature inside the body. Any other request
     * does not, so only an answer with the signature in its header is read here; the body of a
     * receiver that signs nothing stays unread. The payload has arrived by now, so nothing in
     * here can fail the delivery.
     */
    private fun rememberIntegration(
        destination: Destination,
        response: okhttp3.Response,
        read: SourceResponse?,
        requestSignature: String?
    ) {
        val memory = integrationMemory ?: return
        val secret = destination.secret?.takeIf { it.isNotBlank() } ?: return
        if (requestSignature == null) return
        try {
            val answer = read
                ?: if (response.header(WebhookSupport.SIGNATURE_HEADER) != null) readSourceResponse(response, requestSignature) else return
            if (WriteBackPayload.isFromIntegration(answer.body, answer.signature, secret, requestSignature)) {
                memory.remember(destination)
            }
        } catch (e: Exception) {
            // Not learned now; the next answer is another chance.
        }
    }

    private fun readSourceResponse(response: okhttp3.Response, requestSignature: String?): SourceResponse {
        val limit = WriteBackPayload.MAX_BODY_BYTES
        val bytes = response.body.byteStream().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (out.size() <= limit) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
        val oversized = bytes.size > limit
        return SourceResponse(
            body = if (oversized) ByteArray(0) else bytes,
            signature = response.header(WebhookSupport.SIGNATURE_HEADER),
            requestSignature = requestSignature,
            oversized = oversized
        )
    }

    private fun logWebhookCall(
        url: String,
        timestamp: Long,
        statusCode: Int?,
        success: Boolean,
        errorMessage: String?,
        rawPayload: String?,
        note: String? = null
    ) {
        val recorder = logRecorder ?: context?.let { recordIn(it) } ?: return
        val log = WebhookLog(
            id = UUID.randomUUID().toString(),
            timestamp = timestamp,
            url = url,
            statusCode = statusCode,
            success = success,
            errorMessage = errorMessage,
            dataType = dataType,
            recordCount = recordCount,
            rawPayload = rawPayload,
            logType = logType.name,
            note = note
        )
        // The POST's answer alone decides delivered or failed (P2-22). A log that cannot be
        // written (a full disk, a broken log file) would otherwise turn a payload the receiver
        // took into a failure, queued and sent again: a duplicate in a receiver that only
        // inserts.
        try {
            recorder(log, success)
        } catch (e: Exception) {
            // The row is lost; the delivery stands.
        }
    }

    private fun recordIn(context: Context): (WebhookLog, Boolean) -> Unit = { log, success ->
        if (success && countSuccess) {
            LifetimeStats.recordDelivery(context, recordCount ?: 0, log.rawPayload?.length ?: 0, logType)
        }
        if (!success || logSuccess) PreferencesManager(context).addWebhookLog(log)
    }

    companion object {
        private const val TIMEOUT_SECONDS = 10L
        private const val MAX_RETRIES = 3
        private const val INITIAL_RETRY_DELAY_MS = 1000L

        /** Everything about the client except the certificate, which needs a Context. */
        internal fun baseClientBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            // The app retries on its own terms (postToUrl), so OkHttp must not add its own
            // attempts underneath: it repeats a 408 once inside every attempt, which made a
            // request timeout six requests instead of three (F8 of P2-4). A connection that
            // fails is still tried on the next address (fast fallback is separate from this),
            // and one that drops is retried by the app with its backoff.
            .retryOnConnectionFailure(false)
            // OkHttp does not follow redirects: it would repeat the body, the signature and the
            // custom headers to wherever the Location points, another host or plain http://,
            // past the cleartext check that only saw the configured URL, and it turns a POST
            // into a GET on 301 and 302. postToUrl follows a redirect on the same host itself
            // (WebhookSupport.followableRedirect); any other 3xx fails the delivery, and the
            // log names where it pointed.
            .followRedirects(false)
            .followSslRedirects(false)

        /** The log line for a response that was not a success. */
        internal fun failureMessage(response: okhttp3.Response): String =
            if (response.code in 300..399) {
                val target = response.header("Location")?.let { response.request.url.resolve(it)?.host }
                if (WebhookSupport.isAppsScriptSignIn(response.request.url.toString(), target)) {
                    WebhookSupport.appsScriptSignInMessage(response.code)
                } else {
                    WebhookSupport.redirectMessage(response.code, target)
                }
            } else {
                "HTTP ${response.code}: ${response.message}"
            }
    }
}
