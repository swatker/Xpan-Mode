package com.xpanmode.camera.processing

import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

data class QueueSnapshot(
    val pendingCount: Int,
    val latestUri: Uri?,
    val lastMessage: String?
)

object ProcessingQueueState {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(QueueSnapshot) -> Unit>()

    @Volatile
    private var snapshot = QueueSnapshot(0, null, null)

    fun current(): QueueSnapshot = snapshot

    fun addListener(listener: (QueueSnapshot) -> Unit) {
        listeners.add(listener)
        mainHandler.post { listener(snapshot) }
    }

    fun removeListener(listener: (QueueSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun update(pendingCount: Int? = null, latestUri: Uri? = null, lastMessage: String? = null) {
        val prev = snapshot
        val next = QueueSnapshot(
            pendingCount = pendingCount ?: prev.pendingCount,
            latestUri = latestUri ?: prev.latestUri,
            lastMessage = lastMessage ?: prev.lastMessage
        )
        snapshot = next
        mainHandler.post {
            for (listener in listeners) {
                listener(next)
            }
        }
    }
}
