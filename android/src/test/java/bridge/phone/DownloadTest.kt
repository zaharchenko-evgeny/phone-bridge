package bridge.phone

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class DownloadTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val data = ByteArray(700_000) { (it * 31 % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private val temp by lazy { File(folder.root, "m.download") }
    private val target by lazy { File(folder.root, "m") }
    @Before fun start() = server.start()
    @After fun stop() = server.shutdown()

    private fun body(from: Int = 0) = Buffer().write(data, from, data.size - from)
    private fun run(hash: String = sha, size: Long = data.size.toLong()) = runCatching { runBlocking {
        Download(server.url("/m").toString(), temp, size, setOf(hash)).run(OkHttpClient(), target) {}
    } }.exceptionOrNull()

    @Test fun goesOnAfterAnInterruption() {
        server.enqueue(MockResponse().setBody(body()).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        assertTrue(run() is IOException)
        assertFalse(target.exists())
        val kept = temp.length().toInt()
        assertTrue(kept in 1 until data.size)
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $kept-${data.size - 1}/${data.size}").setBody(body(kept)))
        assertNull(run())
        assertArrayEquals(data, target.readBytes())
        assertFalse(temp.exists())
        assertNull(server.takeRequest().getHeader("Range"))
        assertEquals("bytes=$kept-", server.takeRequest().getHeader("Range"))
    }

    @Test fun startsAgainWhenTheServerIgnoresTheRange() {
        temp.writeBytes(ByteArray(1000) { 7 })
        server.enqueue(MockResponse().setBody(body()))
        assertNull(run())
        assertArrayEquals(data, target.readBytes())
    }

    @Test fun aCompleteFileNeedsNoRequest() {
        temp.writeBytes(data)
        assertNull(run())
        assertTrue(target.exists())
        assertEquals(0, server.requestCount)
    }

    @Test fun aWrongFileIsDiscarded() {
        server.enqueue(MockResponse().setBody(body()))
        assertEquals("integrity", run(hash = "0".repeat(64))?.message)
        server.enqueue(MockResponse().setBody(body()))
        assertEquals("size", run(size = 1000)?.message)
        temp.writeBytes(ByteArray(10))
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 5-9/10").setBody("x"))
        assertEquals("size", run()?.message)
        assertFalse(temp.exists()); assertFalse(target.exists())
    }

    @Test fun aMissingReleaseKeepsWhatIsHere() {
        temp.writeBytes(data.copyOf(500))
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals("HTTP 404", run()?.message)
        assertEquals(500L, temp.length())
    }
}
