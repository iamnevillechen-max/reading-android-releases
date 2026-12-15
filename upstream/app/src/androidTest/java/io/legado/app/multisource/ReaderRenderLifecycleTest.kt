package io.legado.app.multisource

import android.graphics.Canvas
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.utils.canvasrecorder.BaseCanvasRecorder
import io.legado.app.utils.canvasrecorder.CanvasRecorderLocked
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class ReaderRenderLifecycleTest {

    @Test(timeout = 15_000)
    fun drawingQueuedDuringPageRecyclingCanFinishAndRecordAgain() {
        val enteredRecycle = CountDownLatch(1)
        val allowRecycle = CountDownLatch(1)
        val completedRecycle = CountDownLatch(1)
        val drawn = CountDownLatch(1)
        val canvas = Canvas()
        val recorder = CanvasRecorderLocked(object : TestRecorder(canvas) {
            override fun recycle() {
                super.recycle()
                enteredRecycle.countDown()
                check(allowRecycle.await(5, TimeUnit.SECONDS))
            }

            override fun draw(canvas: Canvas) {
                check(completedRecycle.await(5, TimeUnit.SECONDS))
                drawn.countDown()
            }
        })
        val recycler = FutureTask {
            recorder.recycle()
            completedRecycle.countDown()
        }
        val draw = FutureTask { recorder.draw(canvas) }
        thread(isDaemon = true) { recycler.run() }
        try {
            assertTrue(enteredRecycle.await(5, TimeUnit.SECONDS))
            val drawingThread = thread(isDaemon = true) { draw.run() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            while (drawingThread.state != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
            assertTrue("A draw must wait for the same page to be recycled",
                drawingThread.state == Thread.State.WAITING)
        } finally {
            allowRecycle.countDown()
        }
        recycler.get(5, TimeUnit.SECONDS)
        draw.get(5, TimeUnit.SECONDS)
        assertTrue(drawn.count == 0L)
        recorder.beginRecording(32, 32)
        recorder.endRecording()
        assertFalse(recorder.isLocked())
    }

    @Test
    fun recordingFailureReleasesThePageForTheNextFrame() {
        val canvas = Canvas()
        var failBegin = true
        var failEnd = false
        val recorder = CanvasRecorderLocked(object : TestRecorder(canvas) {
            override fun beginRecording(width: Int, height: Int): Canvas {
                check(!failBegin)
                return super.beginRecording(width, height)
            }

            override fun endRecording() {
                check(!failEnd)
                super.endRecording()
            }
        })
        assertTrue(runCatching { recorder.beginRecording(32, 32) }.exceptionOrNull() is IllegalStateException)
        assertFalse("A failed start must release the recording lock", recorder.isLocked())
        failBegin = false
        recorder.beginRecording(32, 32)
        failEnd = true
        assertTrue(runCatching { recorder.endRecording() }.exceptionOrNull() is IllegalStateException)
        assertFalse("A failed finish must release the recording lock", recorder.isLocked())
        failEnd = false
        recorder.beginRecording(32, 32)
        recorder.endRecording()
    }

    private open class TestRecorder(private val canvas: Canvas) : BaseCanvasRecorder() {
        override val width = 32
        override val height = 32
        override fun beginRecording(width: Int, height: Int) = canvas
        override fun draw(canvas: Canvas) = Unit
    }
}
