package com.comsat.audio.captions

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionControllerTest {
    private class Decoder : SpeechDecoder {
        var resets = 0
        var closed = false
        override fun accept(samples: FloatArray, sampleRate: Int, emit: (String) -> Unit) {
            check(!closed)
            emit("   ")
            emit(" call " + samples.single().toInt())
        }
        override fun reset() { resets++ }
        override fun close() { closed = true }
    }

    private suspend fun await(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) delay(5)
    }

    @Test fun rebufferPreservesActiveSessionUntilPlaybackStops() {
        val initial: CaptionStream? = null
        assertEquals(null, initial.forPlayback(playing = false, rebuffering = true))
        val first = checkNotNull(initial.forPlayback(playing = true, rebuffering = false))
        val waiting = first.forPlayback(playing = false, rebuffering = true)
        assertTrue(waiting === first)
        assertTrue(waiting.forPlayback(playing = true, rebuffering = false) === first)
        val stopped = waiting.forPlayback(playing = false, rebuffering = false)
        assertEquals(null, stopped)
        assertTrue(stopped.forPlayback(playing = true, rebuffering = false) !== first)
    }

    @Test fun optInHistoryDiscontinuityAndVisibility() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        val enabled = MutableStateFlow(false)
        val input = CaptionStream()
        val source = MutableStateFlow<CaptionStream?>(input)
        val decoders = mutableListOf<Decoder>()
        val controller = CaptionController(scope, enabled, source,
            prepare = { File(".") }, decoder = { Decoder().also { decoders.add(it) } },
            worker = Dispatchers.Unconfined)
        try {
            controller.setVisible(true)
            assertFalse(input.listening)
            enabled.value = true
            await { input.listening }
            for (i in 1..55) input.offer(floatArrayOf(i.toFloat()), 16_000)
            await { controller.state.value.lines.lastOrNull()?.text == "call 55" }
            val lines = controller.state.value.lines
            assertEquals(50, lines.size)
            assertEquals("call 6", lines.first().text)
            assertEquals(50, lines.map { it.id }.distinct().size)
            input.discontinuity()
            input.offer(floatArrayOf(56f), 16_000)
            await { decoders.single().resets == 1 }
            controller.setVisible(false)
            await { !input.listening && decoders.single().closed }
            input.offer(floatArrayOf(57f), 16_000)
            controller.setVisible(true)
            await { input.listening }
            assertEquals("call 56", controller.state.value.lines.last().text)
            source.value = null
            await { !input.listening && controller.state.value.lines.isEmpty() }
            assertTrue(decoders.all { it.closed })
            enabled.value = false
            await { controller.state.value == CaptionState() }
        } finally {
            scope.cancel()
        }
    }

    @Test fun failureRetryAndDisabledNoDownload() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        val enabled = MutableStateFlow(false)
        var calls = 0
        val controller = CaptionController(scope, enabled, MutableStateFlow(null),
            prepare = { progress ->
                progress(32)
                if (++calls == 1) throw IOException("offline")
                File(".")
            })
        try {
            delay(30)
            assertEquals(0, calls)
            enabled.value = true
            await { controller.state.value.phase == CaptionPhase.ERROR }
            controller.retry()
            await { controller.state.value.phase == CaptionPhase.READY }
            assertEquals(2, calls)
            assertEquals(100, controller.state.value.percent)
        } finally {
            scope.cancel()
        }
    }

    @Test fun retuneDuringRecognitionDropsLateResult() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        val old = CaptionStream()
        val fresh = CaptionStream()
        val source = MutableStateFlow<CaptionStream?>(old)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val controller = CaptionController(scope, MutableStateFlow(true), source, { File(".") },
            decoder = {
                object : SpeechDecoder {
                    override fun reset() = Unit
                    override fun close() = Unit
                    override fun accept(samples: FloatArray, sampleRate: Int, emit: (String) -> Unit) {
                        started.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        emit("old")
                    }
                }
            })
        try {
            controller.setVisible(true)
            await { old.listening }
            old.offer(floatArrayOf(1f), 16_000)
            await { started.count == 0L }
            source.value = fresh
            release.countDown()
            await { fresh.listening }
            assertFalse(old.listening)
            assertTrue(controller.state.value.lines.isEmpty())
        } finally {
            release.countDown()
            scope.cancel()
        }
    }
}
