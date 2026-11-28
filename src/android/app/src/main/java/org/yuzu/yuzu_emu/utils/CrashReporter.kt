// SPDX-FileCopyrightText: Copyright 2026 PixelEmu contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.yuzu.yuzu_emu.utils

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import java.io.File
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.yuzu.yuzu_emu.BuildConfig

/**
 * Collects the reason of the previous process death (native tombstone or Java exception) so it
 * can be shown and copied on the next launch, without adb.
 */
object CrashReporter {
    private const val PREF_LAST_REPORTED_EXIT = "pixelemu_last_reported_exit"
    private const val JAVA_CRASH_FILE = "pixelemu_java_crash.txt"
    private const val REPORT_FILE = "pixelemu_crash.txt"
    private const val MAX_FRAMES = 48
    private const val LOG_TAIL_BYTES = 256 * 1024
    private const val LOG_TAIL_LINES = 120

    /** Report of the previous crash, if it has not been shown yet. */
    @Volatile
    var pendingReport: String? = null
        private set

    private var pendingTimestamp = 0L

    /** Must run before the native log is initialized so the previous session's log is intact. */
    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val writer = StringWriter()
                throwable.printStackTrace(PrintWriter(writer))
                File(context.filesDir, JAVA_CRASH_FILE)
                    .writeText("Thread: ${thread.name}\n$writer")
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }

        try {
            collect(context)
        } catch (e: Throwable) {
            android.util.Log.e("PixelEmu", "Failed to collect the previous crash", e)
        }
    }

    fun markReported(context: Context) {
        if (pendingTimestamp != 0L) {
            PreferenceManager.getDefaultSharedPreferences(context).edit {
                putLong(PREF_LAST_REPORTED_EXIT, pendingTimestamp)
            }
        }
        pendingReport = null
    }

    private fun collect(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return
        }
        val activityManager = context.getSystemService(ActivityManager::class.java) ?: return
        val exit = activityManager
            .getHistoricalProcessExitReasons(context.packageName, 0, 1)
            .firstOrNull() ?: return
        val isCrash = exit.reason == ApplicationExitInfo.REASON_CRASH ||
            exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
        val lastReported = PreferenceManager.getDefaultSharedPreferences(context)
            .getLong(PREF_LAST_REPORTED_EXIT, 0L)
        if (!isCrash || exit.timestamp <= lastReported) {
            return
        }

        val report = StringBuilder()
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(exit.timestamp))
        report.appendLine("PixelEmu crash report")
        report.appendLine("App: ${BuildConfig.APPLICATION_ID} ${BuildConfig.VERSION_NAME}")
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            " (${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL})"
        } else {
            ""
        }
        report.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}$soc")
        report.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        report.appendLine("Build: ${Build.DISPLAY}")
        report.appendLine("Exit: ${reasonName(exit.reason)} at $date, ${exit.description}")
        report.appendLine()

        if (exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
            val trace = try {
                exit.traceInputStream?.use { it.readBytes() }
            } catch (_: Throwable) {
                null
            }
            if (trace == null || trace.isEmpty()) {
                report.appendLine("(no native tombstone available)")
            } else {
                try {
                    Tombstone.format(trace, report)
                } catch (e: Throwable) {
                    report.appendLine("(could not parse tombstone, ${trace.size} bytes: $e)")
                }
            }
        } else {
            val javaCrash = File(context.filesDir, JAVA_CRASH_FILE)
            report.appendLine(
                if (javaCrash.exists()) javaCrash.readText() else "(no Java stack trace saved)"
            )
        }

        val logFile = context.getExternalFilesDir(null)?.let { File(it, "log/eden_log.txt") }
        if (logFile != null && logFile.exists()) {
            report.appendLine()
            report.appendLine("--- Last lines of eden_log.txt ---")
            report.append(readTail(logFile))
        }

        val text = report.toString()
        try {
            context.getExternalFilesDir(null)?.let { File(it, REPORT_FILE).writeText(text) }
        } catch (_: Throwable) {
        }
        pendingTimestamp = exit.timestamp
        pendingReport = text
    }

    private fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "Java crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        else -> "reason $reason"
    }

    /** Last lines of the log, without the settings dump printed when a game starts. */
    private fun readTail(file: File): String {
        RandomAccessFile(file, "r").use { raf ->
            val start = (raf.length() - LOG_TAIL_BYTES).coerceAtLeast(0)
            raf.seek(start)
            val bytes = ByteArray((raf.length() - start).toInt())
            raf.readFully(bytes)
            val text = String(bytes, Charsets.UTF_8)
            val lines = (if (start > 0) text.substringAfter('\n') else text)
                .lines()
                .filterNot { it.contains("LogSettings: -- ") }
            return lines.takeLast(LOG_TAIL_LINES).joinToString("\n", postfix = "\n")
        }
    }

    /** Minimal reader for the tombstone protobuf (system/core/debuggerd/proto/tombstone.proto). */
    private object Tombstone {
        private class Reader(private val buf: ByteArray, private var pos: Int, private val end: Int) {
            constructor(buf: ByteArray) : this(buf, 0, buf.size)

            fun hasMore() = pos < end

            fun varint(): Long {
                var result = 0L
                var shift = 0
                while (shift < 64) {
                    val b = buf[pos++].toInt() and 0xFF
                    result = result or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) {
                        return result
                    }
                    shift += 7
                }
                error("bad varint")
            }

            fun message(): Reader {
                val length = varint().toInt()
                val reader = Reader(buf, pos, pos + length)
                pos += length
                return reader
            }

            fun string(): String {
                val length = varint().toInt()
                val text = String(buf, pos, length, Charsets.UTF_8)
                pos += length
                return text
            }

            fun skip(wireType: Int) {
                when (wireType) {
                    0 -> varint()
                    1 -> pos += 8
                    2 -> {
                        // Read the length first: varint() advances pos.
                        val length = varint().toInt()
                        pos += length
                    }
                    5 -> pos += 4
                    else -> error("bad wire type $wireType")
                }
            }

            /** Calls [block] for each field; fields it does not consume (returns false) are skipped. */
            inline fun forEachField(block: Reader.(field: Int, wireType: Int) -> Boolean) {
                while (hasMore()) {
                    val tag = varint().toInt()
                    val field = tag ushr 3
                    val wireType = tag and 7
                    if (!block(field, wireType)) {
                        skip(wireType)
                    }
                }
            }
        }

        private class Frame(
            var relPc: Long = 0,
            var function: String = "",
            var offset: Long = 0,
            var file: String = ""
        )

        private class Thread(
            var id: Long = 0,
            var name: String = "",
            var taggedAddrCtrl: Long = 0,
            val frames: MutableList<Frame> = mutableListOf()
        )

        fun format(data: ByteArray, out: StringBuilder) {
            var tid = 0L
            var abortMessage = ""
            var pageSize = 0L
            var signal = ""
            val causes = mutableListOf<String>()
            val threads = mutableMapOf<Long, Thread>()

            Reader(data).forEachField { field, _ ->
                when (field) {
                    6 -> tid = varint()
                    10 -> signal = parseSignal(message())
                    14 -> abortMessage = string()
                    15 -> message().forEachField { f, _ ->
                        if (f == 1) causes.add(string())
                        f == 1
                    }
                    16 -> {
                        var key = 0L
                        var thread: Thread? = null
                        message().forEachField { f, _ ->
                            when (f) {
                                1 -> key = varint()
                                2 -> thread = parseThread(message())
                                else -> return@forEachField false
                            }
                            true
                        }
                        thread?.let { threads[key] = it }
                    }
                    22 -> pageSize = varint()
                    else -> return@forEachField false
                }
                true
            }

            out.appendLine("Signal: $signal")
            if (abortMessage.isNotEmpty()) out.appendLine("Abort message: $abortMessage")
            causes.forEach { out.appendLine("Cause: $it") }
            if (pageSize != 0L) out.appendLine("Page size: $pageSize")
            val crashed = threads[tid]
            if (crashed == null) {
                out.appendLine("(crashing thread $tid not found)")
                return
            }
            out.appendLine(
                "Thread: ${crashed.name} (tid ${crashed.id}), " +
                    "tagged_addr_ctrl=0x${crashed.taggedAddrCtrl.toULong().toString(16)}"
            )
            crashed.frames.take(MAX_FRAMES).forEachIndexed { index, frame ->
                val function = if (frame.function.isNotEmpty()) {
                    " (${frame.function}+${frame.offset})"
                } else {
                    ""
                }
                out.appendLine(
                    "  #%02d pc %016x  %s%s".format(
                        index,
                        frame.relPc,
                        frame.file.substringAfterLast('/'),
                        function
                    )
                )
            }
        }

        private fun parseSignal(reader: Reader): String {
            var number = 0L
            var name = ""
            var codeName = ""
            var hasFault = false
            var fault = 0L
            reader.forEachField { field, _ ->
                when (field) {
                    1 -> number = varint()
                    2 -> name = string()
                    4 -> codeName = string()
                    8 -> hasFault = varint() != 0L
                    9 -> fault = varint()
                    else -> return@forEachField false
                }
                true
            }
            val faultText = if (hasFault) ", fault addr 0x${fault.toULong().toString(16)}" else ""
            return "$name ($number), $codeName$faultText"
        }

        private fun parseThread(reader: Reader): Thread {
            val thread = Thread()
            reader.forEachField { field, _ ->
                when (field) {
                    1 -> thread.id = varint()
                    2 -> thread.name = string()
                    4 -> thread.frames.add(parseFrame(message()))
                    6 -> thread.taggedAddrCtrl = varint()
                    else -> return@forEachField false
                }
                true
            }
            return thread
        }

        private fun parseFrame(reader: Reader): Frame {
            val frame = Frame()
            reader.forEachField { field, _ ->
                when (field) {
                    1 -> frame.relPc = varint()
                    4 -> frame.function = string()
                    5 -> frame.offset = varint()
                    6 -> frame.file = string()
                    else -> return@forEachField false
                }
                true
            }
            return frame
        }
    }
}
