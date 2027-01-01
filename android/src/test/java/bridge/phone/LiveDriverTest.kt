package bridge.phone

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Runs the real driver against a local server. It shows the protocol, not the quality of a cloud model. */
class LiveDriverTest {
    private val server = MockWebServer()
    private val key = "sk-test-0123456789abcdefghij"
    private val http = OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).build()
    private fun driver() = LiveDriver(key, "test-model", "Chat", http, server.url("/v1/responses").toString())
    @After fun stop() = server.shutdown()

    private fun call(name: String, args: String) = MockResponse().setBody(JSONObject().put("output", JSONArray()
        .put(JSONObject().put("type", "reasoning"))
        .put(JSONObject().put("type", "function_call").put("call_id", "c").put("name", name).put("arguments", args))).toString())
    private fun act(vararg moves: Pair<Int, String?>) = call("act", JSONObject().put("actions", JSONArray(moves.map {
        JSONObject().put("number", it.first).put("text", it.second ?: JSONObject.NULL) })).toString())
    private fun done(evidence: String) = call("done", JSONObject().put("evidence", evidence).toString())

    /** A chat: write a message, send it, and it appears in the list. */
    private class Chat : ScreenPort {
        var field = ""
        var sent = emptyList<String>()
        val log = mutableListOf<String>()
        override suspend fun observe() = Observation(
            listOf(Control(Operation.TYPE, "Message"), Control(Operation.TAP, "Send"), Control(Operation.TAP, "Call"),
                Control(Operation.BACK, "Back")), sent + listOfNotNull(field.ifEmpty { null }?.let { "Message: $it" }))
        override suspend fun perform(number: Int, seen: Observation): Boolean? {
            log.add(seen.controls[number - 1].label)
            if (number == 2 && field.isNotEmpty()) { sent = sent + field; field = "" }
            return true
        }
        override suspend fun type(number: Int, seen: Observation, text: String): Boolean? {
            log.add("type"); field = text; return true
        }
    }
    private val screen = runBlocking { Chat().observe() }
    private fun next(d: LiveDriver = driver()) = runBlocking { d.next("g", emptyList(), emptyList(), screen, null, false) }
    private fun fails(message: String) = assertEquals(message,
        assertThrows(LiveDriver.Failure::class.java) { next() }.message)

    @Test fun writesItsOwnTextAndSendsItInOneTurn() = runBlocking {
        server.enqueue(act(1 to "Буду в семь", 2 to null))
        server.enqueue(done("Буду в семь"))
        val chat = Chat()
        val d = driver()
        val result = AgentLoop(maxActions = LiveDriver.MAX_ACTIONS).run("tell them I come at seven", chat, d)
        assertEquals(Outcome.DONE, result.outcome)
        assertEquals(listOf("type", "Send"), chat.log)
        assertEquals(2, d.calls)
        val sent = server.takeRequest()
        assertEquals("Bearer $key", sent.getHeader("Authorization"))
        assertFalse(sent.path!!.contains(key))
        val body = JSONObject(sent.body.readUtf8())
        assertFalse(body.toString().contains(key))
        assertEquals("test-model", body.getString("model"))
        assertFalse(body.getBoolean("store"))
        assertEquals("required", body.getString("tool_choice"))
        assertTrue(body.getString("input").contains("TYPE text into Message"))
        val tools = body.getJSONArray("tools")
        for (i in 0 until tools.length()) assertTrue(tools.getJSONObject(i).getBoolean("strict"))
        // The second turn tells the model what its actions did.
        assertTrue(JSONObject(server.takeRequest().body.readUtf8()).getString("input").contains("1. TYPE \"Буду в семь\" into Message"))
    }

    @Test fun completionNeedsWordsThatAreOnTheScreen() = runBlocking {
        repeat(3) { server.enqueue(done("Message delivered")) }
        assertEquals("completion not confirmed", AgentLoop().run("send hi", Chat(), driver()).reason)
    }

    @Test fun malformedAnswersTouchNothing() {
        val bad = listOf(act(0 to null), act(9 to null), act(1 to null), act(1 to ""), act(1 to "x".repeat(LiveDriver.MAX_TEXT + 1)),
            act(), act(*Array(LiveDriver.MAX_BATCH + 1) { 2 to null }), call("act", "{"), call("act", """{"actions":[{"number":1.5,"text":"a"}]}"""),
            call("open_app", "{}"), MockResponse().setBody("{}"))
        for (answer in bad) { server.enqueue(answer); assertEquals(Decision.Invalid, next()) }
        server.enqueue(call("give_up", "{}"))
        assertEquals(Decision.GiveUp, next())
        // Text for a button is dropped, never typed somewhere else.
        server.enqueue(act(2 to "hello"))
        assertEquals(Decision.Act(listOf(Move(2))), next())
    }

    @Test fun errorsAreFixedMessagesWithoutTheKeyOrTheAnswer() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("Incorrect API key provided: $key")); fails("OpenAI rejected the key")
        server.enqueue(MockResponse().setResponseCode(429)); fails("OpenAI limit or balance reached")
        server.enqueue(MockResponse().setResponseCode(404)); fails("OpenAI rejected the request. Check the model name")
        repeat(2) { server.enqueue(MockResponse().setResponseCode(503)) }; fails("OpenAI is unavailable")
        server.enqueue(MockResponse().setBody("<html>")); fails("OpenAI sent an unreadable answer")
        repeat(4) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) }; fails("No connection to OpenAI")
    }

    @Test fun modelWithoutReasoningStillWorks() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"param":"reasoning.effort"}}"""))
        server.enqueue(act(2 to null))
        assertEquals(Decision.Act(listOf(Move(2))), next())
        assertTrue(JSONObject(server.takeRequest().body.readUtf8()).has("reasoning"))
        assertFalse(JSONObject(server.takeRequest().body.readUtf8()).has("reasoning"))
    }

    @Test fun cancellingTheTaskDropsTheRequest() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val started = System.nanoTime()
        val job = launch(Dispatchers.Default) { driver().next("g", emptyList(), emptyList(), screen, null, false) }
        server.takeRequest()
        job.cancelAndJoin()
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2500)
    }
}
