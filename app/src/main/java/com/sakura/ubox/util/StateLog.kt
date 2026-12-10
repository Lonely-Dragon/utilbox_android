package com.sakura.ubox.util

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 持久化状态日志：把权限/服务/任务的关键状态变化追加写入应用外部私有目录，
 * 弥补 logcat 环形缓冲太小、进程被强杀后历史即丢失的问题，让「上次运行到哪一步、
 * 权限当时是什么状态」始终可查。
 *
 * 读取：adb shell cat /sdcard/Android/data/com.sakura.ubox/files/logs/ubox-state.log
 * 超过约 512KB 时轮转为 .1（只保留一份历史）。写失败不影响主流程。
 */
object StateLog {

    private const val TAG = "StateLog"
    private const val LOG_NAME = "ubox-state.log"
    private const val MAX_BYTES = 512 * 1024L

    private val lock = Any()
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun log(context: Context, event: String) {
        val line = timeFormat.format(Date()) + " " + event + "\n"
        Log.d(TAG, line.trimEnd())
        synchronized(lock) {
            try {
                val dir = File(context.getExternalFilesDir(null), "logs")
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, LOG_NAME)
                if (file.length() > MAX_BYTES) {
                    file.renameTo(File(dir, "$LOG_NAME.1"))
                }
                file.appendText(line, Charsets.UTF_8)
            } catch (t: Throwable) {
                Log.w(TAG, "write state log failed: ${t.message}")
            }
        }
    }
}