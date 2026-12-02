package io.github.kid141252010.fantastic.data

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque

/** Bounded, URL-free Apple motion-art diagnostics shared with the Settings report. */
internal class AppleMotionDiagnostics {
    private val lock = Any()
    private val events = ArrayDeque<String>()
    private val _report = MutableStateFlow("")
    val report = _report.asStateFlow()

    fun record(event: String) {
        val line = "${SystemClock.elapsedRealtime()}ms ${event.take(MAX_EVENT_LENGTH)}"
        synchronized(lock) {
            while (events.size >= MAX_EVENTS) events.removeFirst()
            events.addLast(line)
            _report.value = events.joinToString("\n")
        }
        Log.i(TAG, line)
    }

    private companion object {
        const val MAX_EVENTS = 32
        const val MAX_EVENT_LENGTH = 200
        const val TAG = "FantasticMotion"
    }
}
