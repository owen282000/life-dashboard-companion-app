package com.owen282000.lifedashboard

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

/**
 * Home Assistant answers a webhook it does not know, as while it starts, with an empty 200.
 * Where the integration has answered before, that is no delivery; anywhere else it still is.
 */
class IntegrationSilentTest {

    private val secret = "0123456789abcdef0123456789abcdef"
    private val payload = """{"source":"health_connect"}"""

    private val server = MockWebServer()

    private val remembered = mutableSetOf<String>()
    private val memory = object : IntegrationMemory {
        override fun knows(destination: Destination) = destination.id in remembered
        override fun remember(destination: Destination) {
            remembered += destination.id
        }
    }
    private val logs = mutableListOf<WebhookLog>()

    @Before
    fun start() = server.start(InetAddress.getByName("127.0.0.1"), 0)

    @After
    fun stop() = server.close()

    private val homeAssistant get() = Destination("ha", server.url("/api/webhook/abc").toString(), secret = secret)

    private fun manager(
        vararg destinations: Destination,
        source: SourcePost? = null,
        answerCheck: ((Destination, SourceResponse) -> String?)? = null
    ) = WebhookManager(
        destinations = destinations.toList(),
        source = source,
        allowHttpOverride = true,
        logRecorder = { log, _ -> logs += log },
        answerCheck = answerCheck,
        integrationMemoryOverride = memory
    )

    /** Answers every request with the first of [answers] left, and the last one from then on. */
    private fun answering(vararg answers: (RecordedRequest) -> MockResponse) {
        val left = ArrayDeque(answers.toList())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                synchronized(left) { if (left.size > 1) left.removeFirst() else left.first() }(request)
        }
    }

    private val empty: (RecordedRequest) -> MockResponse = { MockResponse(code = 200) }

    private fun answerTo(request: RecordedRequest, announce: String = """"version":"1.11.0","writeback":1,"signed_body":1"""): String =
        """{"life_dashboard":{$announce},"writeback":{"in_reply_to":"${request.headers[WebhookSupport.SIGNATURE_HEADER]}","configured":[]}}"""

    /** Signed in the header, which is how a sync without Receive is answered. */
    private fun signed(text: String, key: String = secret): MockResponse = MockResponse.Builder()
        .code(200)
        .setHeader(WebhookSupport.SIGNATURE_HEADER, WebhookSupport.responseSignature(text.toByteArray(), key))
        .body(text)
        .build()

    private val integration: (RecordedRequest) -> MockResponse = { signed(answerTo(it)) }

    /** What Home Assistant Cloud leaves of an answer to a request that asked for the signed body. */
    private val throughTheCloud: (RecordedRequest) -> MockResponse = { request ->
        val text = answerTo(request)
        val signature = WebhookSupport.responseSignature(text.toByteArray(), secret)
        MockResponse.Builder().code(200).body("""{"life_dashboard_signed":1,"answer":${JsonPrimitive(text)},"signature":"$signature"}""").build()
    }

    @Test
    fun anEmptyAnswerWhereTheIntegrationAnsweredBeforeIsNoDelivery() = runTest {
        answering(integration, empty)
        assertTrue(manager(homeAssistant).postData(payload).isSuccess)

        val failure = manager(homeAssistant).postData(payload).exceptionOrNull()

        assertNotNull("an empty 200 counted as delivered", failure)
        // Kept in the outbox like an outage, not skipped like a payload that was refused.
        assertFalse(failure is PayloadRefusedException)
        assertEquals("tried three times, like a 503", 1 + 3, server.requestCount)
        assertEquals("Home Assistant answered, but the Life Dashboard integration did not", FailureReason.of(failure))
        val row = logs.last()
        assertFalse(row.success)
        assertEquals(200, row.statusCode)
        assertTrue(row.errorMessage, row.errorMessage!!.endsWith(WebhookSupport.INTEGRATION_SILENT_MESSAGE))
    }

    @Test
    fun aPayloadSentWhileHomeAssistantStartsArrivesOnTheNextAttempt() = runTest {
        remembered += homeAssistant.id
        // Without a Content-Length as well: a proxy in between may send the answer in chunks.
        answering({ MockResponse.Builder().code(200).chunkedBody("", 8).build() }, integration)

        assertTrue(manager(homeAssistant).postData(payload).isSuccess)

        assertEquals(2, server.requestCount)
        assertEquals(server.takeRequest().body, server.takeRequest().body)
        assertEquals("Recovered on attempt 2 of 3", logs.single().note)
    }

    /** A proxy can give the webhook an address that does not look like Home Assistant's. */
    @Test
    fun theAddressDoesNotMatterForTheProof() = runTest {
        answering(integration)
        val proxied = Destination("proxied", server.url("/phone").toString(), secret = secret)

        assertTrue(manager(proxied).postData(payload).isSuccess)

        assertEquals(setOf("proxied"), remembered)
    }

    @Test
    fun anEmptyAnswerAnywhereElseIsStillADelivery() = runTest {
        answering(empty)

        assertTrue(manager(homeAssistant).postData(payload).isSuccess)
        assertTrue(manager(homeAssistant.copy(secret = null)).postData(payload).isSuccess)
        assertTrue(manager(Destination("n8n", server.url("/webhook/abc").toString(), secret = secret)).postData(payload).isSuccess)

        assertEquals("one request each", 3, server.requestCount)
        assertEquals(emptySet<String>(), remembered)
    }

    @Test
    fun anotherAnswerWhereTheIntegrationAnsweredBeforeIsStillADelivery() = runTest {
        remembered += homeAssistant.id
        answering({ MockResponse.Builder().code(200).body("ok").build() })

        assertTrue(manager(homeAssistant).postData(payload).isSuccess)

        assertEquals(1, server.requestCount)
    }

    @Test
    fun onlyAVerifiedAnswerOfTheIntegrationCounts() = runTest {
        val notTheIntegration = listOf<(RecordedRequest) -> MockResponse>(
            // The Life Dashboard Stack signs its answers too, without a write-back protocol.
            { signed(answerTo(it, """"receiver":"life-dashboard-stack","version":"1.3.0"""")) },
            { MockResponse.Builder().code(200).body(answerTo(it)).build() },
            { signed(answerTo(it), key = "another secret") },
            { signed("""{"life_dashboard":{"writeback":1},"writeback":{"in_reply_to":"sha256=00"}}""") },
            { signed("not json") },
            { MockResponse.Builder().code(200).body("""{"message":"Workflow was started"}""").build() }
        )
        for ((i, answer) in notTheIntegration.withIndex()) {
            answering(answer)
            assertTrue("answer $i", manager(homeAssistant).postData(payload).isSuccess)
            assertEquals("answer $i", emptySet<String>(), remembered)
        }
    }

    @Test
    fun anAnswerThatBreaksOffDoesNotUndoTheDelivery() = runTest {
        answering({
            MockResponse.Builder().code(200).setHeader(WebhookSupport.SIGNATURE_HEADER, "sha256=00")
                .body("x".repeat(100_000)).onResponseBody(SocketEffect.CloseSocket()).build()
        })

        assertTrue(manager(homeAssistant).postData(payload).isSuccess)

        assertEquals("sent once", 1, server.requestCount)
        assertEquals(emptySet<String>(), remembered)
    }

    /** The one way for an address on Home Assistant Cloud without Receive: only a ping and Receive ask for the signed body. */
    @Test
    fun theTestPingLearnsItThroughHomeAssistantCloud() = runTest {
        val cloud = Destination("cloud", server.url("/gAAAAB").toString(), secret = secret)
        answering(throughTheCloud, empty)

        assertTrue(manager(cloud, answerCheck = { _, _ -> null }).postData(payload).isSuccess)
        assertEquals(setOf("cloud"), remembered)

        assertTrue("a ping says so too", manager(cloud, answerCheck = { _, _ -> null }).postData(payload).isFailure)
    }

    @Test
    fun theSourceOfReceiveLearnsItToo() = runTest {
        val source = SourcePost(homeAssistant.url, """{"writeback":{"answer":"body"}}""")
        answering(throughTheCloud, empty)

        val outcome = manager(homeAssistant, source = source).postData(payload)
        assertTrue("its answer still reaches Receive", outcome.getOrNull()!!.sourceResponse!!.body.isNotEmpty())
        assertEquals(setOf("ha"), remembered)

        // No answer to handle, so the acks the request carried stay stored.
        assertTrue(manager(homeAssistant, source = source).postData(payload).isFailure)
    }

    @Test
    fun anotherDestinationIsNotHeldUp() = runTest {
        remembered += homeAssistant.id
        answering(empty)
        val stack = Destination("stack", server.url("/health").toString(), secret = "stack-secret")

        val outcome = manager(homeAssistant, stack).postData(payload).getOrNull()

        assertEquals(listOf(homeAssistant.url), outcome?.missedUrls)
    }

    @Test
    fun theSharedVectorsAgree() {
        val cases = Json.parseToJsonElement(
            javaClass.classLoader!!.getResourceAsStream("protocol/answers.json")!!.use { it.readBytes().toString(Charsets.UTF_8) }
        ).jsonObject.getValue("cases").jsonArray.map { it.jsonObject }
        for (case in cases) {
            val response = case.getValue("response").jsonObject
            val expect = case.getValue("expect").jsonObject
            assertEquals(
                case.getValue("name").jsonPrimitive.content,
                // The integration with a clock that is off is still the integration.
                expect.getValue("accept").jsonPrimitive.boolean || expect["reason"]?.jsonPrimitive?.content == "issued_at",
                WriteBackPayload.isFromIntegration(
                    body = response.getValue("body").jsonPrimitive.content.toByteArray(),
                    signatureHeader = response.getValue("headers").jsonObject["X-Signature"]?.jsonPrimitive?.content,
                    secret = case.getValue("secret").jsonPrimitive.content,
                    requestSignature = case.getValue("request_signature").jsonPrimitive.content
                )
            )
        }
    }
}
