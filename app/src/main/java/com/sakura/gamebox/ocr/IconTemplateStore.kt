package com.sakura.gamebox.ocr

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 图标模板仓库：按 [IconRef] 下载 / 缓存 / 加载模板图为灰度 Mat。
 *
 * 后端图标库把图片按内容 sha256 命名存放在 `/static/script-icons/<sha256>.png`，
 * 且该静态目录不走激活码鉴权，客户端可直接 GET。
 * 本地以 `cacheKey`（hash 优先，缺失时用 id）为文件名缓存 PNG，
 * hash 变了就说明图换了，旧文件自动失效。
 *
 * 加载是阻塞操作（网络 + OpenCV），只能在 IO 线程调用：
 * 绑定脚本后由 ScriptSwitchActivity / MainActivity 在协程里预热。
 */
object IconTemplateStore {
    private const val TAG = "IconTemplateStore"
    private const val BASE_URL = "http://134.175.64.76:18000"
    private const val TIMEOUT_MS = 15_000
    private const val CACHE_DIR = "icon-templates"

    /**
     * 模板与失败记录都会被多个线程访问：
     * 绑定脚本时的预热协程、脚本循环的识别线程、界面线程的状态展示。
     * 统一用 [lock] 保护，避免 HashMap 并发写坏。
     */
    private val lock = Any()
    private val templates = HashMap<String, IconTemplate>()
    private val failed = HashSet<String>()

    @Volatile
    private var cacheDir: File? = null

    fun init(context: Context) {
        if (cacheDir != null) return
        cacheDir = File(context.applicationContext.filesDir, CACHE_DIR).apply { mkdirs() }
    }

    /** 已加载的模板（供匹配使用）；未加载返回 null。 */
    fun get(ref: IconRef): IconTemplate? = synchronized(lock) { templates[ref.cacheKey] }

    /**
     * 确保 [refs] 对应的模板都已加载；返回成功加载的数量。
     * 失败的 ref 记入 [failed]，同一进程内不再重试网络，避免每帧卡在超时上。
     */
    fun ensureLoaded(refs: List<IconRef>): Int {
        var ok = 0
        for (ref in refs) {
            if (synchronized(lock) { templates.containsKey(ref.cacheKey) }) {
                ok++
                continue
            }
            if (synchronized(lock) { failed.contains(ref.cacheKey) }) continue
            val template = runCatching { load(ref) }.getOrElse { error ->
                Log.w(TAG, "load icon ${ref.id} failed: ${error.message}")
                synchronized(lock) { failed += ref.cacheKey }
                null
            }
            if (template != null) {
                synchronized(lock) { templates[ref.cacheKey] = template }
                ok++
            }
        }
        return ok
    }

    /** 规则里引用到的所有图标（供绑定脚本后预热）。 */
    fun refsOf(rules: List<OcrRule>): List<IconRef> =
        rules.mapNotNull { if (it.triggerType == TriggerType.ICON) it.icon else null }
            .distinctBy { it.cacheKey }

    /**
     * 绑定脚本后预热：把规则引用的模板全部下载并加载成 Mat。
     * 走 IO 线程，网络失败只记日志，不阻塞脚本切换流程。
     */
    suspend fun preload(rules: List<OcrRule>): Int {
        val refs = refsOf(rules)
        if (refs.isEmpty()) return 0
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            // 用户主动切脚本时会重新下载：清掉上次的失败记录，避免一次网络抖动导致
            // 该模板在进程存活期内永久不可用。
            synchronized(lock) { failed.removeAll(refs.map { it.cacheKey }.toSet()) }
            ensureLoaded(refs)
        }
    }

    /**
     * 进程重启后规则是从 SharedPreferences 恢复的，不会走绑定脚本流程，
     * 因此脚本循环启动前必须补一次加载（本地已有缓存时只是读文件，很便宜）。
     * 在调用线程同步执行，失败只记日志。
     */
    fun ensureLoadedForRules(rules: List<OcrRule>): Int {
        val refs = refsOf(rules)
        if (refs.isEmpty()) return 0
        return ensureLoaded(refs)
    }

    fun release() {
        synchronized(lock) {
            templates.values.forEach { runCatching { it.release() } }
            templates.clear()
            failed.clear()
        }
    }

    private fun load(ref: IconRef): IconTemplate? {
        val file = ensureFile(ref) ?: return null
        val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: run {
            Log.w(TAG, "decode icon ${ref.id} failed: ${file.absolutePath}")
            return null
        }
        return try {
            val rgba = Mat()
            Utils.bitmapToMat(bitmap, rgba)
            val gray = Mat()
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            rgba.release()
            IconTemplate(ref, gray)
        } finally {
            bitmap.recycle()
        }
    }

    /** 本地有就用本地，否则下载。 */
    private fun ensureFile(ref: IconRef): File? {
        val dir = cacheDir ?: return null
        val target = File(dir, "${ref.cacheKey}.png")
        if (target.isFile && target.length() > 0L) return target
        val url = buildUrl(ref) ?: run {
            Log.w(TAG, "icon ${ref.id} has neither hash nor file")
            return null
        }
        return try {
            val bytes = download(url)
            if (bytes.isEmpty()) return null
            val tmp = File(dir, "${ref.cacheKey}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return null
            }
            target
        } catch (e: IOException) {
            Log.w(TAG, "download icon ${ref.id} failed: ${e.message}")
            null
        }
    }

    /** file 字段优先（可能是 `/static/...` 或完整 URL），否则按 hash 拼默认路径。 */
    private fun buildUrl(ref: IconRef): String? {
        val file = ref.file.trim()
        if (file.startsWith("http://") || file.startsWith("https://")) return file
        if (file.isNotEmpty()) return BASE_URL + if (file.startsWith("/")) file else "/$file"
        if (ref.hash.isNotBlank()) return "$BASE_URL/static/script-icons/${ref.hash}.png"
        return null
    }

    private fun download(urlString: String): ByteArray {
        val conn = URL(urlString).openConnection() as HttpURLConnection
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.requestMethod = "GET"
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code for $urlString")
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}
