package dev.tunein.tv

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Logs to logcat and to a file. Some TV ROMs (including TCL's) hide app logs from logcat, so the
 * file is the reliable way to see what happened. It lives in the app's external files folder so
 * it can be read from release builds too:
 *   adb shell cat /sdcard/Android/data/dev.tunein.tv/files/tunein.log
 */
object L {
    private const val MAX_BYTES = 1_000_000L
    @Volatile private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    // TV storage is slow and busy while a movie downloads: never make the UI thread wait for it.
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "log").apply { isDaemon = true } }

    /** [dir] is preferred (external, adb-readable); [legacyDir] held the log in older versions. */
    fun init(dir: File, legacyDir: File? = null) {
        dir.mkdirs()
        val f = File(dir, "tunein.log")
        // Carry over a log written by an older version, so nothing from before an update is lost.
        if (legacyDir != null && legacyDir != dir) {
            for (name in listOf("tunein.log.1", "tunein.log")) {
                val old = File(legacyDir, name)
                if (old.exists()) runCatching { f.appendText(old.readText()); old.delete() }
            }
        }
        file = f
    }

    fun i(tag: String, msg: String) = write("I", tag, msg, null).also { Log.i(tag, msg) }
    fun w(tag: String, msg: String, t: Throwable? = null) = write("W", tag, msg, t).also { Log.w(tag, msg, t) }
    fun e(tag: String, msg: String, t: Throwable? = null) = write("E", tag, msg, t).also { Log.e(tag, msg, t) }

    private fun write(level: String, tag: String, msg: String, t: Throwable?) {
        val at = Date()
        writer.execute { append(at, level, tag, msg, t) }
    }

    private fun append(at: Date, level: String, tag: String, msg: String, t: Throwable?) {
        val f = file ?: return
        runCatching {
            if (f.length() > MAX_BYTES) f.renameTo(File(f.parentFile, "tunein.log.1"))
            val line = buildString {
                append(fmt.format(at)).append(' ').append(level).append(' ').append(tag).append(": ").append(msg)
                if (t != null) append(" | ").append(t.javaClass.simpleName).append(": ").append(t.message)
                append('\n')
            }
            f.appendText(line)
        }
    }
}
