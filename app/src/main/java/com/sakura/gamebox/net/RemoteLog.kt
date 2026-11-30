package com.sakura.gamebox.net

import android.content.Context
import android.os.Build
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * 远程日志上报（后端 POST /logs，无需鉴权）。
 *
 * 为什么需要：脚本跑在游戏前台，adb logcat 只有在设备连电脑时可用；
 * 用户报「识别/点击有问题」时，只能靠这条通道把现场带回服务端排查。
 *
 * 设计约束：
 *  - 单线程队列串行上报，避免和 OCR 抢 CPU，也避免并发写日志把带宽打满；
 *  - 队列满直接丢弃最旧的，绝不阻塞调用方（脚本主循环）；
 *  - 失败只记本地日志，不重试（日志不值得为它拖慢脚本）；
 *  - 用 HttpURLConnection，不新增依赖。
 */
object RemoteLog {

    private const val TAG = "GameboxRemoteLog"
    private const val BASE_URL = "http://134.175.64.76:18000"
    private const val TIMEOUT_MS = 8_000
    private const val QUEUE_CAPACITY = 64
    private const val DETAIL_MAX = 2000

    /** action 约定：script（脚本步骤）/ bind / unbind / verify / error */
    const val ACTION_SCRIPT = "script"
    const val ACTION_BIND = "bind"
    const val ACTION_UNBIND = "unbind"
    const val ACTION_VERIFY = "verify"
    const val ACTION_ERROR = "error"

    @Volatile
    private var activationCode: String = ""

    @Volatile
    private var enabled: Boolean = true

    private val executor = ThreadPoolExecutor(
        1, 1, 30L, TimeUnit.SECONDS,
        ArrayBlockingQueue(QUEUE_CAPACITY),
        { r -> Thread(r, "gamebox-remote-log").apply { isDaemon = true } },
        // 队列满：静默丢弃，宁可丢日志也不能阻塞脚本。
        ThreadPoolExecutor.DiscardOldestPolicy()
    )

    /** 绑定脚本时调用：记录当前激活码，后续上报自动带上。 */
    fun setActivationCode(code: String?) {
        activationCode = code?.trim().orEmpty()
    }

    fun setEnabled(value: Boolean) {
        enabled = value
    }

    /**
     * 异步上报一条日志。
     * @param detail 现场信息，超长会被截断到 2000 字符（后端也有同样上限）。
     */
    fun log(action: String, detail: String) {
        if (!enabled) return
        val code = activationCode
        if (code.isBlank()) return
        val text = detail.take(DETAIL_MAX)
        runCatching {
            executor.execute { send(code, action, text) }
        }.onFailure {
            Log.w(TAG, "enqueue failed: ${it.message}")
        }
    }

    /** 上报脚本轮次摘要，供服务端还原「第几轮、命中什么、耗时多少」。 */
    fun logScriptRound(round: Long, matched: String, ocrMs: Long, iconMs: Long, textCount: Int) {
        log(
            ACTION_SCRIPT,
            "第${round}轮：命中=${matched.ifBlank { "无" }} ocr=${ocrMs}ms icon=${iconMs}ms 文字块=${textCount}"
        )
    }

    private fun send(code: String, action: String, detail: String) {
        var conn: HttpURLConnection? = null
        try {
            conn = URL("$BASE_URL/logs").openConnection() as HttpURLConnection
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val body = JSONObject()
                .put("code", code)
                .put("action", action)
                .put("detail", detail)
                .put("mac", deviceTag())
                .toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            if (status !in 200..299) {
                val err = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                Log.w(TAG, "upload failed: HTTP $status ${err?.take(120).orEmpty()}")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "upload error: ${t.message}")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 后端 mac 字段用于区分设备，这里用厂商+型号+序列片段拼一个稳定标识。 */
    private fun deviceTag(): String = buildString {
        append(Build.MANUFACTURER).append('-').append(Build.MODEL)
    }.replace(' ', '_').take(64)
}
