package com.comsat.audio.captions

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class CaptionPhase { OFF, DOWNLOADING, READY, LISTENING, ERROR }
data class CaptionLine(val id: Long, val text: String)
data class CaptionState(
    val enabled: Boolean = false,
    val phase: CaptionPhase = CaptionPhase.OFF,
    val percent: Int = 0,
    val lines: List<CaptionLine> = emptyList()
)

internal interface SpeechDecoder : AutoCloseable {
    fun accept(samples: FloatArray, sampleRate: Int, emit: (String) -> Unit)
    fun reset()
}

/**
 * One continuous period of ATC playback. Only the player thread writes. No replay:
 * after a pause, a new collector cannot receive PCM from a previous screen.
 */
internal class CaptionStream {
    data class Block(val sequence: Long, val samples: FloatArray, val rate: Int)

    private val queue = MutableSharedFlow<Block>(
        extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private var sequence = 0L
    val blocks: Flow<Block> get() = queue
    val listening get() = queue.subscriptionCount.value > 0

    fun discontinuity() { sequence++ }
    fun offer(samples: FloatArray, rate: Int) {
        queue.tryEmit(Block(sequence++, samples, rate))
    }
}

// Preserve the decoder and history during rebuffering. Initial buffering
// must not allocate a decoder before the player has actually started.
internal fun CaptionStream?.forPlayback(playing: Boolean, rebuffering: Boolean): CaptionStream? =
    when {
        playing -> this ?: CaptionStream()
        rebuffering -> this
        else -> null
    }

/** Owned by the shared screen ViewModel. Native work is serialized off the playback thread. */
internal class CaptionController(
    scope: CoroutineScope,
    enabled: Flow<Boolean>,
    private val source: StateFlow<CaptionStream?>,
    private val prepare: suspend ((Int) -> Unit) -> File,
    private val decoder: (File) -> SpeechDecoder = ::CaptionEngine,
    private val worker: CoroutineDispatcher = Dispatchers.Default
) {
    private val visible = MutableStateFlow(false)
    private val attempts = MutableStateFlow(0L)
    private val mutable = MutableStateFlow(CaptionState())
    val state: StateFlow<CaptionState> = mutable
    private var nextId = 0L

    fun setVisible(value: Boolean) { visible.value = value }
    fun retry() { if (state.value.phase == CaptionPhase.ERROR) attempts.value++ }

    init {
        scope.launch {
            combine(enabled.distinctUntilChanged(), attempts) { on, _ -> on }.collectLatest { on ->
                if (!on) {
                    mutable.value = CaptionState()
                    return@collectLatest
                }
                mutable.value = CaptionState(true, CaptionPhase.DOWNLOADING)
                try {
                    val dir = prepare { progress -> mutable.update { it.copy(percent = progress) } }
                    listen(dir)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    mutable.value = CaptionState(true, CaptionPhase.ERROR)
                } catch (_: LinkageError) {
                    // A missing or incompatible native library must not stop the radio.
                    mutable.value = CaptionState(true, CaptionPhase.ERROR)
                }
            }
        }
    }

    private suspend fun listen(dir: File) {
        var previous: CaptionStream? = null
        combine(source, visible) { stream, shown -> stream to shown }.collectLatest { (stream, shown) ->
            // Hide/show retains history. A retune or disconnect invalidates the entire session.
            val history = if (stream === previous) mutable.value.lines else emptyList()
            previous = stream
            mutable.value = CaptionState(true, CaptionPhase.READY, 100, history)
            if (stream == null || !shown) return@collectLatest
            withContext(worker) {
                decoder(dir).use { engine ->
                    ensureActive()
                    mutable.update { it.copy(phase = CaptionPhase.LISTENING) }
                    var expected: Long? = null
                    stream.blocks.collect { block ->
                        ensureActive()
                        // A slow device can lose blocks. Never splice two halves of different calls.
                        if (expected != null && expected != block.sequence) engine.reset()
                        expected = block.sequence + 1
                        engine.accept(block.samples, block.rate) { result ->
                            ensureActive()
                            if (source.value === stream && visible.value && result.isNotBlank()) {
                                val line = CaptionLine(nextId++, result.trim())
                                mutable.update { it.copy(lines = (it.lines + line).takeLast(50)) }
                            }
                        }
                    }
                }
            }
        }
    }
}
