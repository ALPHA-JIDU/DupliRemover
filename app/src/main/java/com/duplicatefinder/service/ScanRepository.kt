package com.duplicatefinder.service

import com.duplicatefinder.hash.HashControl
import com.duplicatefinder.hash.ScanCancelledException
import com.duplicatefinder.model.DuplicateGroup
import com.duplicatefinder.model.ScanProgress
import com.duplicatefinder.model.ScanState
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

class PausableHashControl : HashControl {
    private val lock = Object()
    private val paused = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    fun pause() {
        paused.set(true)
    }

    fun resume() {
        synchronized(lock) {
            paused.set(false)
            lock.notifyAll()
        }
    }

    fun cancel() {
        synchronized(lock) {
            cancelled.set(true)
            paused.set(false)
            lock.notifyAll()
        }
    }

    fun isPaused(): Boolean = paused.get()
    fun isCancelled(): Boolean = cancelled.get()

    override fun checkpoint() {
        if (cancelled.get()) {
            throw ScanCancelledException()
        }
        if (paused.get()) {
            synchronized(lock) {
                while (paused.get() && !cancelled.get()) {
                    try {
                        lock.wait(250L)
                    } catch (_: InterruptedException) {
                        if (cancelled.get()) throw ScanCancelledException()
                    }
                }
            }
        }
        if (cancelled.get()) {
            throw ScanCancelledException()
        }
    }
}

object ScanRepository {
    private val listeners = CopyOnWriteArraySet<(ScanProgress) -> Unit>()

    @Volatile
    var progress: ScanProgress = ScanProgress()
        private set

    @Volatile
    var groups: List<DuplicateGroup> = emptyList()
        private set

    @Volatile
    var activeControl: PausableHashControl? = null

    fun addListener(listener: (ScanProgress) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (ScanProgress) -> Unit) {
        listeners.remove(listener)
    }

    fun updateProgress(next: ScanProgress) {
        progress = next
        for (listener in listeners) {
            listener(next)
        }
    }

    fun updateGroups(next: List<DuplicateGroup>) {
        groups = next
    }

    fun isRunning(): Boolean {
        return progress.state == ScanState.SCANNING || progress.state == ScanState.PAUSED
    }

    fun reset() {
        groups = emptyList()
        updateProgress(ScanProgress(state = ScanState.IDLE))
    }
}
