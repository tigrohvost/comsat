package com.comsat.audio.captions

import android.content.Context
import com.comsat.audio.di.AppModule
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.toByteString
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private const val OPEN_ATC =
    "https://huggingface.co/srinath-exe/openatc-asr-110m/resolve/f46cdacc73b16540119b7f97f80915aa581e4a83/"

private val assets = listOf(
    CaptionAsset(
        OPEN_ATC + "encoder.int8.onnx", 131_112_997L,
        "9e1a1544ae8ac8798600734071435dcec16bd8a9c32ebf51fb0d81cc6a596d9a"
    ),
    CaptionAsset(
        OPEN_ATC + "decoder.int8.onnx", 3_955_863L,
        "51ba8a1becaea2dee127529072ef2d858f081f469b9e537b9f40602cc2cee030"
    ),
    CaptionAsset(
        OPEN_ATC + "joiner.int8.onnx", 1_411_400L,
        "ea053834f4bab1e182831ce367cc0c1550f0804f47c90969f2c02d49e8f5ed7b"
    ),
    CaptionAsset(
        OPEN_ATC + "tokens.txt", 9_953L,
        "450e56bd2f036fe5b6aa821865838cc5aa9d8b0106134ce9a9ba0664abe6cd10"
    ),
    CaptionAsset(
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx", 643_854L,
        "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"
    )
)

@Singleton
class CaptionModels @Inject constructor(@ApplicationContext context: Context) {
    private val store by lazy {
        // Never share dispatchers or timeouts with the two live audio streams.
        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(1, TimeUnit.HOURS)
            .followSslRedirects(false)
            .build()
        CaptionModelStore(File(context.noBackupFilesDir, "captions/openatc-v2"), client, assets)
    }

    suspend fun prepare(progress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
        store.prepare(progress)
    }
}

internal data class CaptionAsset(val url: String, val size: Long, val sha256: String) {
    val name: String get() = url.substringAfterLast('/')
}

internal class CaptionModelStore(
    private val directory: File,
    private val calls: Call.Factory,
    private val files: List<CaptionAsset>
) {
    private val mutex = Mutex()

    // The recognizer only sees a directory after the entire pinned set passes validation.
    suspend fun prepare(progress: (Int) -> Unit): File = mutex.withLock {
        if (!directory.mkdirs() && !directory.isDirectory) throw IOException("No model directory")
        val total = files.sumOf { it.size }
        var done = 0L
        var last = -1
        for (asset in files) {
            currentCoroutineContext().ensureActive()
            val target = File(directory, asset.name)
            if (!valid(target, asset)) {
                Files.deleteIfExists(target.toPath())
                val part = File(directory, asset.name + ".part")
                if (part.length() >= asset.size && !valid(part, asset)) {
                    Files.delete(part.toPath())
                }
                if (part.length() < asset.size) {
                    download(asset, part) { written ->
                        val percent = ((done + written) * 100 / total).toInt().coerceAtMost(99)
                        if (percent > last) {
                            last = percent
                            progress(percent)
                        }
                    }
                    if (!valid(part, asset)) {
                        Files.deleteIfExists(part.toPath())
                        throw IOException("Invalid model checksum for ${asset.name}")
                    }
                }
                if (!part.renameTo(target)) throw IOException("Cannot install ${asset.name}")
            }
            done += asset.size
        }
        currentCoroutineContext().ensureActive()
        progress(100)
        directory
    }

    private suspend fun valid(file: File, asset: CaptionAsset): Boolean {
        if (file.length() != asset.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().toByteString().hex() == asset.sha256
    }

    private suspend fun download(asset: CaptionAsset, part: File, report: (Long) -> Unit) {
        val offset = part.length()
        val request = Request.Builder()
            .url(asset.url)
            .header("User-Agent", AppModule.USER_AGENT)
            .header("Accept-Encoding", "identity")
            .apply { if (offset > 0) header("Range", "bytes=$offset-") }
            .build()
        val call = calls.newCall(request)
        // Keep cancellation wired through the response body, including a stalled read.
        // Synchronous IO here holds the mutex until the previous writer has closed.
        suspendCancellableCoroutine<Unit> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(runCatching {
                call.execute().use { response ->
                    val append = response.code == 206
                    if (append || response.code == 416) {
                        val expected = "bytes $offset-${asset.size - 1}/${asset.size}"
                        if (!append || response.header("Content-Range") != expected) {
                            Files.deleteIfExists(part.toPath())
                            throw IOException("Bad model range for ${asset.name}")
                        }
                    } else if (response.code != 200) {
                        throw IOException("Model download failed (HTTP ${response.code})")
                    }
                    // A server ignoring Range returns a complete 200. Replace, never append.
                    var written = if (append) offset else 0L
                    val length = response.body.contentLength()
                    if (length >= 0 && length != asset.size - written) {
                        throw IOException("Bad model length for ${asset.name}")
                    }
                    report(written)
                    FileOutputStream(part, append).use { output ->
                        val input = response.body.byteStream()
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            continuation.context.ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (written + n > asset.size) throw IOException("Oversized model")
                            output.write(buffer, 0, n)
                            written += n
                            report(written)
                        }
                        if (written != asset.size) throw IOException("Incomplete model")
                    }
                }
            })
        }
    }
}
