package com.comsat.audio.captions

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

/** One owner on the caption worker. Only completed transmissions go to the recognizer. */
internal class CaptionEngine(modelDir: File) : SpeechDecoder {
    private val vad = Vad(
        config = VadModelConfig(
            sampleRate = SpeechFrames.RATE,
            sileroVadModelConfig = SileroVadModelConfig(
                model = modelDir.resolve("silero_vad.onnx").absolutePath,
                windowSize = SpeechFrames.WINDOW,
                threshold = 0.5f,
                minSpeechDuration = 0.18f,
                minSilenceDuration = 0.5f,
                maxSpeechDuration = 10f
            )
        )
    )

    private val recognizer = try {
        OfflineRecognizer(
            config = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = modelDir.resolve("encoder.int8.onnx").absolutePath,
                        decoder = modelDir.resolve("decoder.int8.onnx").absolutePath,
                        joiner = modelDir.resolve("joiner.int8.onnx").absolutePath
                    ),
                    tokens = modelDir.resolve("tokens.txt").absolutePath,
                    modelType = "nemo_transducer",
                    numThreads = 2
                )
            )
        )
    } catch (failure: Throwable) {
        vad.release()
        throw failure
    }
    private var frames: SpeechFrames? = null
    private var speechSamples = 0
    private var closed = false

    override fun accept(samples: FloatArray, sampleRate: Int, emit: (String) -> Unit) {
        check(!closed)
        if (frames?.inputRate != sampleRate) {
            if (frames != null) reset()
            frames = SpeechFrames(sampleRate)
        }
        checkNotNull(frames).accept(samples) { window ->
            vad.acceptWaveform(window)
            // In sherpa-onnx 2.0.4 the maximum duration only raises the VAD
            // threshold. Also cap continuous speech/noise before decoding it.
            speechSamples = if (vad.isSpeechDetected()) speechSamples + window.size else 0
            val cut = speechSamples >= 12 * SpeechFrames.RATE
            if (cut) vad.flush()
            while (!vad.empty()) {
                val audio = vad.front().samples
                vad.pop()
                recognizer.createStream().use { stream ->
                    stream.acceptWaveform(audio, SpeechFrames.RATE)
                    recognizer.decode(stream)
                    val text = recognizer.getResult(stream).text.trim()
                    if (text.isNotEmpty()) emit(text)
                }
            }
            if (cut) {
                vad.reset()
                speechSamples = 0
            }
        }
    }

    /** A discontinuity discards unfinished speech, including any partial PCM window. */
    override fun reset() {
        check(!closed)
        vad.reset()
        speechSamples = 0
        frames = null
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            recognizer.release()
        } finally {
            vad.release()
        }
    }
}
