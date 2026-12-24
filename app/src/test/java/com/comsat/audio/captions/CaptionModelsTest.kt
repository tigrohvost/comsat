package com.comsat.audio.captions

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CaptionModelsTest {
    @get:Rule val directory = TemporaryFolder()
    private val model = CaptionAsset("https://example.invalid/test.onnx", 6, "abcdef".encodeUtf8().sha256().hex())
    private val installed get() = File(directory.root, model.name)
    private val part get() = File(directory.root, model.name + ".part")

    private fun store(
        assets: List<CaptionAsset> = listOf(model),
        respond: (Interceptor.Chain) -> Response
    ) = CaptionModelStore(directory.root, OkHttpClient.Builder().addInterceptor { respond(it) }.build(), assets)

    private fun response(chain: Interceptor.Chain, body: ResponseBody, range: String? = null) =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(if (range == null) 200 else 206)
            .message("OK")
            .apply { if (range != null) header("Content-Range", range) }
            .body(body)
            .build()

    @Test
    fun `only a verified set reaches 100 percent and reopening works offline`() = runBlocking {
        val assets = listOf(model, model.copy(url = "https://example.invalid/tokens.txt"))
        val states = mutableListOf<Int>()
        val local = store(assets) { chain -> response(chain, "abcdef".toResponseBody()) }
        assertEquals(directory.root, local.prepare { states += it })
        assertEquals(listOf(0, 50, 99, 100), states)
        assertEquals("abcdef", installed.readText())
        assertFalse(part.exists())
        val offline = store(assets) { error("No network expected") }
        assertEquals(directory.root, offline.prepare { assertEquals(100, it) })
    }

    @Test
    fun `retry resumes a partial file and a complete part only needs verification`() = runBlocking {
        part.writeText("abc")
        store { chain ->
            assertEquals("bytes=3-", chain.request().header("Range"))
            assertEquals("identity", chain.request().header("Accept-Encoding"))
            response(chain, "def".toResponseBody(), "bytes 3-5/6")
        }.prepare {}
        assertEquals("abcdef", installed.readText())
        assertTrue(installed.renameTo(part))
        store { error("A completed download survived a restart") }.prepare {}
        assertEquals("abcdef", installed.readText())
    }

    @Test
    fun `ignored range replaces rather than appends and corrupt cache is repaired`() = runBlocking {
        installed.writeText("abcdef".reversed())
        part.writeText("abc")
        store { chain ->
            assertEquals("bytes=3-", chain.request().header("Range"))
            response(chain, "abcdef".toResponseBody())
        }.prepare {}
        assertEquals("abcdef", installed.readText())
    }

    @Test
    fun `invalid range or digest never publishes a model`() = runBlocking {
        part.writeText("abc")
        val wrongRange = store { response(it, "def".toResponseBody(), "bytes 2-4/6") }
        val wrongHash = store { response(it, "xxxxxx".toResponseBody()) }
        for (local in listOf(wrongRange, wrongHash)) {
            val result = runCatching { local.prepare { assertTrue(it < 100) } }
            assertTrue(result.exceptionOrNull() is IOException)
            assertFalse(installed.exists())
            assertFalse(part.exists())
        }
    }

    @Test
    fun `cancellation closes a stalled body and leaves the verified path untouched`() = runBlocking {
        val reading = CountDownLatch(1)
        val cancelled = AtomicBoolean()
        val local = store { chain ->
            val body = object : ResponseBody() {
                val data = object : ForwardingSource(Buffer().writeUtf8("abcdef")) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        reading.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
                        cancelled.set(chain.call().isCanceled())
                        throw IOException("Cancelled")
                    }
                }.buffer()
                override fun contentType() = null
                override fun contentLength() = 6L
                override fun source() = data
            }
            response(chain, body)
        }
        val job = async(Dispatchers.IO) { local.prepare {} }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(cancelled.get())
        assertFalse(installed.exists())
    }
}
