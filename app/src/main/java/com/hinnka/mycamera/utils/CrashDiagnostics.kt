package com.hinnka.mycamera.utils

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.Process
import android.util.Log
import com.hinnka.mycamera.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Persists a bounded application log ring and the last uncaught Java crash.
 *
 * Native SIGSEGV/abort and process kills do not invoke Thread.UncaughtExceptionHandler; the
 * persisted runtime log remains available in those cases, while the fatal report is written for
 * uncaught Java/Kotlin failures.
 */
object CrashDiagnostics {
    private const val TAG = "CrashDiagnostics"
    private const val RUNTIME_LOG_NAME = "recent-camera-diagnostics.log"
    private const val CRASH_REPORT_NAME = "last-crash-report.txt"
    private const val MAX_RUNTIME_LOG_BYTES = 1024L * 1024L
    private const val MAX_REPORT_CHARS = 1_000_000

    private val fileLock = Any()
    private val logWriter = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Photon-CrashLogWriter").apply { isDaemon = true }
    }

    @Volatile
    private var applicationContext: Context? = null

    @Volatile
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    @Volatile
    private var installed = false

    fun install(context: Context) {
        applicationContext = context.applicationContext
        if (installed) return
        synchronized(this) {
            if (installed) return
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            previousHandler = previous
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    val report = writeFatalReport(thread, error)
                    // Best effort: the clipboard service may be unavailable while Android is
                    // tearing the process down. The report is always persisted first, and the
                    // log viewer exposes a manual copy action after the next launch.
                    runCatching {
                        val clipboard = contextClipboardManager()
                        clipboard?.setPrimaryClip(
                            ClipData.newPlainText("Photon camera crash diagnosis", report),
                        )
                    }.onFailure { clipboardError ->
                        Log.w(TAG, "Automatic crash report clipboard copy was unavailable", clipboardError)
                    }
                } catch (diagnosticError: Throwable) {
                    Log.e(TAG, "Unable to persist fatal crash diagnostics", diagnosticError)
                } finally {
                    val delegate = previousHandler
                    if (delegate != null) {
                        delegate.uncaughtException(thread, error)
                    } else {
                        Process.killProcess(Process.myPid())
                        exitProcess(10)
                    }
                }
            }
            installed = true
            PLog.i(TAG, "Persistent crash diagnostics installed")
        }
    }

    /** Called by PLog; disk writes stay off camera, GL, and UI callback threads. */
    fun recordLog(entry: PLog.LogEntry) {
        val context = applicationContext ?: return
        val line = entry.getFormattedLog() + "\n"
        try {
            logWriter.execute {
                try {
                    appendRuntimeLog(File(context.filesDir, RUNTIME_LOG_NAME), line)
                } catch (error: Throwable) {
                    Log.w(TAG, "Unable to append persistent diagnostic log", error)
                }
            }
        } catch (_: RuntimeException) {
            // The process is already shutting down; the in-memory PLog entry remains available.
        }
    }

    fun hasLastCrashReport(context: Context): Boolean =
        File(context.applicationContext.filesDir, CRASH_REPORT_NAME).isFile

    fun readLastCrashReport(context: Context): String? = try {
        File(context.applicationContext.filesDir, CRASH_REPORT_NAME)
            .takeIf(File::isFile)
            ?.readText(Charsets.UTF_8)
    } catch (_: Throwable) {
        null
    }

    fun buildCopyReport(context: Context): String {
        val app = context.applicationContext
        val runtimeLog = readRuntimeLog(app)
        val crashReport = readLastCrashReport(app)
        val liveLogs = runCatching { PLog.getFormattedLogs(app) }.getOrDefault("Unable to format live PLog history.")
        return limitReport(buildString {
            appendLine("=== PHOTON CAMERA FULL DIAGNOSIS ===")
            appendLine("Generated: ${java.util.Date()}")
            appendLine("Package: ${app.packageName}")
            appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine()
            appendLine("=== LAST UNCAUGHT CRASH REPORT ===")
            appendLine(crashReport ?: "No uncaught Java/Kotlin crash report has been saved in this install.")
            appendLine()
            appendLine("=== PERSISTED RECENT RUNTIME LOG ===")
            appendLine(runtimeLog ?: "No persisted runtime log is available.")
            appendLine()
            appendLine("=== CURRENT IN-MEMORY LOG ===")
            appendLine(liveLogs)
            appendLine()
            appendLine("Note: native SIGSEGV/abort, low-level process kill, and force-stop may bypass the Java crash handler.")
        })
    }

    private fun contextClipboardManager(): ClipboardManager? =
        applicationContext?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    private fun writeFatalReport(thread: Thread, error: Throwable): String {
        val context = applicationContext ?: return "Crash report unavailable: application context missing."
        val report = buildString {
            appendLine("=== PHOTON CAMERA FATAL CRASH REPORT ===")
            appendLine("Time: ${java.util.Date()}")
            appendLine("Process: pid=${Process.myPid()}, thread=${thread.name} (#${thread.id})")
            appendLine("Package: ${context.packageName}")
            appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Build: flavor=${BuildConfig.FLAVOR}, type=${BuildConfig.BUILD_TYPE}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, hardware=${Build.HARDWARE}")
            appendLine("Android: ${Build.VERSION.RELEASE}, API=${Build.VERSION.SDK_INT}")
            appendLine("Fingerprint: ${Build.FINGERPRINT}")
            appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Java runtime heap: max=${Runtime.getRuntime().maxMemory()}, " +
                "total=${Runtime.getRuntime().totalMemory()}, free=${Runtime.getRuntime().freeMemory()}")
            appendLine("Native heap: allocated=${Debug.getNativeHeapAllocatedSize()}, " +
                "free=${Debug.getNativeHeapFreeSize()}, size=${Debug.getNativeHeapSize()}")
            try {
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val memory = ActivityManager.MemoryInfo()
                manager?.getMemoryInfo(memory)
                appendLine("Device memory: avail=${memory.availMem}, total=${memory.totalMem}, lowMemory=${memory.lowMemory}")
            } catch (memoryError: Throwable) {
                appendLine("Device memory: unavailable (${memoryError.javaClass.simpleName})")
            }
            appendLine()
            appendLine("=== FATAL EXCEPTION ===")
            appendLine(Log.getStackTraceString(error))
            appendLine()
            appendLine("=== OTHER THREAD SNAPSHOTS ===")
            try {
                Thread.getAllStackTraces().entries
                    .filter { it.key !== thread }
                    .take(32)
                    .forEach { (other, stack) ->
                        appendLine("--- ${other.name} (#${other.id}, state=${other.state}) ---")
                        stack.take(16).forEach { appendLine("    at $it") }
                    }
            } catch (threadError: Throwable) {
                appendLine("Thread snapshots unavailable: ${threadError.javaClass.simpleName}")
            }
            appendLine()
            appendLine("=== LAST PLOG HISTORY (up to 500 entries) ===")
            try {
                PLog.getAllLogs().take(500).forEach { appendLine(it.getFormattedLog()) }
            } catch (logError: Throwable) {
                appendLine("PLog snapshot unavailable: ${logError.javaClass.simpleName}")
            }
            appendLine()
            appendLine("=== PERSISTED RUNTIME LOG ===")
            appendLine(readRuntimeLog(context) ?: "No persisted runtime log is available.")
        }
        val boundedReport = limitReport(report)
        writeAtomically(File(context.filesDir, CRASH_REPORT_NAME), boundedReport)
        return boundedReport
    }

    private fun appendRuntimeLog(file: File, line: String) {
        synchronized(fileLock) {
            file.parentFile?.mkdirs()
            val bytes = (line + if (line.endsWith("\n")) "" else "\n").toByteArray(Charsets.UTF_8)
            if (file.exists() && file.length() + bytes.size > MAX_RUNTIME_LOG_BYTES) {
                val oldText = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
                file.writeText(oldText.takeLast((MAX_RUNTIME_LOG_BYTES / 2L).toInt()), Charsets.UTF_8)
            }
            FileOutputStream(file, true).use { output ->
                output.write(bytes)
                output.flush()
            }
        }
    }

    private fun readRuntimeLog(context: Context): String? = try {
        File(context.filesDir, RUNTIME_LOG_NAME)
            .takeIf(File::isFile)
            ?.readText(Charsets.UTF_8)
    } catch (_: Throwable) {
        null
    }

    private fun writeAtomically(destination: File, content: String) {
        synchronized(fileLock) {
            destination.parentFile?.mkdirs()
            val temporary = File(destination.parentFile, destination.name + ".tmp")
            FileOutputStream(temporary).use { output ->
                output.write(content.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            if (!temporary.renameTo(destination)) {
                destination.writeText(content, Charsets.UTF_8)
                temporary.delete()
            }
        }
    }

    private fun limitReport(report: String): String {
        if (report.length <= MAX_REPORT_CHARS) return report
        val half = MAX_REPORT_CHARS / 2
        return report.take(half) + "\n\n[diagnostic report truncated]\n\n" + report.takeLast(half)
    }
}
