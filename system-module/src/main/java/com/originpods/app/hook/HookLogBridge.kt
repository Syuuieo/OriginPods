package com.originpods.app.hook

import android.os.Bundle
import android.util.Log
import com.originpods.app.runtime.ipc.OriginPodsIpc
import io.github.libxposed.api.XposedModule
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Buffers hook/RFCOMM log lines and forwards them to the app's diagnostics store.
 */
object HookLogBridge {
    private const val MAX_RING_LINES = 300
    private val ringBuffer = ArrayDeque<String>(MAX_RING_LINES)
    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    fun log(
        module: XposedModule?,
        priority: Int,
        tag: String,
        message: String,
        source: String,
        throwable: Throwable? = null,
    ) {
        val fullMessage = if (throwable != null) {
            "$message\n${Log.getStackTraceString(throwable)}"
        } else {
            message
        }
        if (throwable != null) {
            module?.log(priority, tag, message, throwable)
        } else {
            module?.log(priority, tag, message)
        }
        Log.println(priority, tag, fullMessage)

        val singleLine = fullMessage.replace('\r', ' ').replace('\n', '|').trim().take(2048)
        val ts = timeFormat.get()?.format(Date()) ?: "00-00 00:00:00.000"
        val levelChar = when {
            priority >= Log.ERROR -> 'E'
            priority == Log.WARN -> 'W'
            priority == Log.INFO -> 'I'
            else -> 'D'
        }
        val formatted = "$ts $levelChar/$tag [$source]: $singleLine"
        synchronized(ringBuffer) {
            if (ringBuffer.size >= MAX_RING_LINES) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(formatted)
        }

        OriginPodsIpc.publishLog(Bundle().apply {
            putInt("priority", priority)
            putString("tag", tag)
            putString("message", singleLine)
            putString("source", source)
        })
    }

    fun replayToApp() {
        val snapshot = synchronized(ringBuffer) { ArrayList(ringBuffer) }
        for (batch in snapshot.chunked(40)) {
            OriginPodsIpc.publishLog(Bundle().apply {
                putStringArrayList("batch_lines", ArrayList(batch))
            })
        }
    }
}
