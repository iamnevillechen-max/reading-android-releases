package io.legado.app.utils.canvasrecorder

import android.graphics.Canvas
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class CanvasRecorderLocked(private val delegate: CanvasRecorder) : CanvasRecorder by delegate {

    // Recording spans begin/end calls. Recycling releases the graphics resources,
    // but a queued drawing thread must always acquire and release this same lock.
    private val lock = ReentrantLock()

    fun <T> withRecorderLock(action: () -> T): T = lock.withLock(action)

    override fun beginRecording(width: Int, height: Int): Canvas {
        lock.lock()
        try {
            return delegate.beginRecording(width, height)
        } catch (error: Throwable) {
            lock.unlock()
            throw error
        }
    }

    override fun endRecording() {
        try {
            delegate.endRecording()
        } finally {
            lock.unlock()
        }
    }

    override fun draw(canvas: Canvas) = lock.withLock { delegate.draw(canvas) }

    override fun invalidate() = lock.withLock { delegate.invalidate() }

    override fun isLocked(): Boolean = lock.isLocked

    override fun needRecord(): Boolean = lock.withLock { delegate.needRecord() }

    override fun recycle() = lock.withLock { delegate.recycle() }
}
