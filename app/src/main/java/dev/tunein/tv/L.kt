package dev.tunein.tv

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logs to logcat and to files/tunein.log. Some TV ROMs (including TCL's) hide app logs from
 * logcat, so the file is the reliable way to see what happened:
 *   adb shell run-as dev.tunein.tv cat files/tunein.log
 */
object L {
    private const val MAX_BYTES = 1_000_000L
    private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(dir: File) {
        file = File(dir, "tunein.log")
    }

    fun i(tag: String, msg: String) = write("I", tag, msg, null).also { Log.i(tag, msg) }
    fun w(tag: String, msg: String, t: Throwable? = null) = write("W", tag, msg, t).also { Log.w(tag, msg, t) }
    fun e(tag: String, msg: String, t: Throwable? = null) = write("E", tag, msg, t).also { Log.e(tag, msg, t) }

    @Synchronized
    private fun write(level: String, tag: String, msg: String, t: Throwable?) {
        val f = file ?: return
        runCatching {
            if (f.length() > MAX_BYTES) f.renameTo(File(f.parentFile, "tunein.log.1"))
            val line = buildString {
                append(fmt.format(Date())).append(' ').append(level).append(' ').append(tag).append(": ").append(msg)
                if (t != null) append(" | ").append(t.javaClass.simpleName).append(": ").append(t.message)
                append('\n')
            }
            f.appendText(line)
        }
    }
}
