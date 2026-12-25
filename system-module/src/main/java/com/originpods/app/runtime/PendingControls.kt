package com.originpods.app.runtime

import com.originpods.integration.ControlRequest

internal enum class ControlDispatch {
    QUEUED,
    WAITING,
    NOT_READY,
    NOT_CONNECTED,
    UNSUPPORTED,
    BUSY,
    WRITTEN,
    FAILED,
}

internal class PendingControls(
    private val elapsedMillis: () -> Long,
    private val timeoutMillis: Long,
    private val capacity: Int,
) {
    internal data class Entry(
        val request: ControlRequest,
        val expiresAt: Long,
        val onWritten: (Boolean) -> Unit,
    )

    private val entries = ArrayDeque<Entry>()
    val nextDeadline: Long? get() = entries.firstOrNull()?.expiresAt

    fun offer(request: ControlRequest, onWritten: (Boolean) -> Unit): ControlDispatch {
        // A find command must be explicitly retried on the new earbud connection.
        if (request is ControlRequest.SetFindBuds) return ControlDispatch.NOT_READY
        expire()
        if (entries.size >= capacity) return ControlDispatch.BUSY
        entries.addLast(Entry(request, elapsedMillis() + timeoutMillis, onWritten))
        return ControlDispatch.QUEUED
    }

    fun drain(): List<Entry> {
        expire()
        return entries.toList().also { entries.clear() }
    }

    fun expire() {
        val now = elapsedMillis()
        while (entries.firstOrNull()?.expiresAt?.let { it <= now } == true) {
            entries.removeFirst().onWritten(false)
        }
    }

    fun clear() {
        while (entries.isNotEmpty()) entries.removeFirst().onWritten(false)
    }
}
