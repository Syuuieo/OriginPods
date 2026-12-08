package com.originpods.app.hook

import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.libxposed.api.XposedModule
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Buffers hook/RFCOMM log lines inside the hooked process and forwards them to the OriginPods UI
 * via [OriginPodsXposedEntry.ACTION_LOG] so diagnostics work even when the UI process lacks Root.
 */
object HookLogBridge {
    private const val MAX_RING_LINES = 300
    private val ringBuffer = ArrayDeque<String>(MAX_RING_LINES)
    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }

    @Volatile
    var context: Context? = null

    fun attach(ctx: Context) {
        context = ctx.applicationContext ?: ctx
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

        val singleLine = fullMessage.replace('\r', ' ').replace('\n', '|').trim()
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

        val ctx = context ?: return
        runCatching {
            ctx.sendBroadcast(
                Intent(OriginPodsXposedEntry.ACTION_LOG).apply {
                    putExtra("priority", priority)
                    putExtra("tag", tag)
                    putExtra("message", singleLine)
                    putExtra("source", source)
                },
            )
        }
    }

    fun replayToApp(ctx: Context) {
        val snapshot = synchronized(ringBuffer) { ArrayList(ringBuffer) }
        if (snapshot.isEmpty()) return
        runCatching {
            ctx.sendBroadcast(
                Intent(OriginPodsXposedEntry.ACTION_LOG).apply {
                    putStringArrayListExtra("batch_lines", snapshot)
                },
            )
        }
    }
}
