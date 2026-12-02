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
 * 一个 [IconRef] 可能有多种线索（file / hash / id / name），下载时按顺序逐个试，
 * 这样后端只下发图标名称也能落到 `/static/script-icons/<name>.png` 上。
 *
 * 加载是阻塞操作（网络 + OpenCV），只能在 IO 线程调用：
 * 绑定脚本后由 ScriptSwitchActivity / MainActivity 在协程里一次性拉全。
 */
object IconTemplateStore {
    private const val TAG = "IconTemplateStore"
    private const val BASE_URL = "http://134.175.64.76:18000"
    private const val TIMEOUT_MS = 15_000
    private const val CACHE_DIR = "icon-templates"
    private const val STATIC_DIR = "/static/script-icons"

    /**
     * 模板与失败记录都会被多个线程访问：
     * 绑定脚本时的预热协程、脚本循环的识别线程、界面线程的状态展示。
     * 统一用 [lock] 保护，避免 HashMap 并发写坏。
     */
    private val lock = Any()
    private val templates = HashMap<String, IconTemplate>()
    private val failed = HashSet<String>()

    /** cacheKey -> 最近一次失败原因，供界面/日志说明「为什么这个图标没拉到」。 */
    private val lastErrors = HashMap<String, String>()

    @Volatile
    private var cacheDir: File? = null

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        if (cacheDir != null) return
        appContext = context.applicationContext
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
                Log.w(TAG, "load icon ${label(ref)} failed: ${error.message}")
                noteError(ref, error.message ?: "加载异常")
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

    /**
     * 绑定脚本时一次性拉全「脚本涉及的图标」：下载 PNG + 加载成灰度 Mat。
     *
     * 与 [ensureLoaded] 的区别是：会清掉上一次的失败记录再重试（用户主动切脚本/重拉配置
     * 时网络抖动不该让图标在进程存活期内永久不可用），并返回逐条失败原因供界面展示。
     */
    suspend fun preloadRefs(refs: List<IconRef>): PreloadReport {
        val unique = refs.distinctBy { it.cacheKey }
        if (unique.isEmpty()) return PreloadReport(0, 0, emptyList())
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            synchronized(lock) {
                unique.forEach { ref ->
                    failed.remove(ref.cacheKey)
                    lastErrors.remove(ref.cacheKey)
                }
            }
            Log.i(TAG, "preload ${unique.size} icon(s): ${unique.joinToString { label(it) }}")
            ensureLoaded(unique)
            val (loaded, fails) = synchronized(lock) {
                val ok = unique.count { templates.containsKey(it.cacheKey) }
                val bad = unique.filter { !templates.containsKey(it.cacheKey) }
                    .map { label(it) to (lastErrors[it.cacheKey] ?: "未加载") }
                ok to bad
            }
            Log.i(TAG, "preload done: ok=$loaded fail=${fails.size}")
            fails.forEach { (name, reason) -> Log.w(TAG, "icon $name 拉取失败：$reason") }
            PreloadReport(unique.size, loaded, fails)
        }
    }

    /** 规则里引用到的所有图标（供脚本循环启动前兜底加载）。 */
    fun refsOf(rules: List<OcrRule>): List<IconRef> =
        rules.mapNotNull { if (it.triggerType == TriggerType.ICON) it.icon else null }
            .distinctBy { it.cacheKey }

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
            lastErrors.clear()
        }
    }

    private fun load(ref: IconRef): IconTemplate? {
        val file = ensureFile(ref) ?: return null
        val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: run {
            Log.w(TAG, "decode icon ${label(ref)} failed: ${file.absolutePath}")
            noteError(ref, "图片解码失败：${file.name}")
            return null
        }
        return try {
            // OpenCV 的 native 库目前只在 OcrEngine 初始化时 load，图标模板会比 OCR 更早用到 Mat
            // （绑定脚本阶段就会建模板），这里自己确保一次，避免顺序依赖导致模板加载失败。
            appContext?.let { com.paddle.ocr.util.OpenCVUtils.init(it) }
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

    /** 本地有就用本地，否则按候选 URL 依次下载。 */
    private fun ensureFile(ref: IconRef): File? {
        val dir = cacheDir ?: return null
        val target = File(dir, "${ref.cacheKey}.png")
        if (target.isFile && target.length() > 0L) return target

        val urls = candidateUrls(ref)
        if (urls.isEmpty()) {
            Log.w(TAG, "icon ${label(ref)} 既没有 hash / file，也没有可用名称")
            noteError(ref, "缺少 hash/file，无法拼出下载地址")
            return null
        }
        var lastError = ""
        for (url in urls) {
            try {
                val bytes = download(url)
                if (bytes.isEmpty()) {
                    lastError = "空响应：$url"
                    continue
                }
                val tmp = File(dir, "${ref.cacheKey}.tmp")
                tmp.writeBytes(bytes)
                if (tmp.renameTo(target)) {
                    Log.i(TAG, "icon ${label(ref)} 下载成功：$url (${bytes.size}B)")
                    return target
                }
                tmp.delete()
                lastError = "写入缓存失败：$url"
            } catch (e: IOException) {
                lastError = e.message ?: "下载异常：$url"
                Log.d(TAG, "icon ${label(ref)} 试下载失败：$lastError")
            }
        }
        noteError(ref, lastError.ifBlank { "下载失败" })
        return null
    }

    /**
     * 一个图标可能只带 hash，也可能只带名称，或后端内联了完整 file 路径。
     * 按「最精确 → 最宽松」的顺序生成候选地址，去重后逐个尝试。
     */
    private fun candidateUrls(ref: IconRef): List<String> {
        val out = LinkedHashSet<String>()
        val file = ref.file.trim()
        if (file.startsWith("http://") || file.startsWith("https://")) {
            out += file
        } else if (file.isNotEmpty()) {
            out += BASE_URL + if (file.startsWith("/")) file else "/$file"
        }
        if (ref.hash.isNotBlank()) out += "$BASE_URL$STATIC_DIR/${ref.hash}.png"
        for (raw in listOf(ref.id, ref.name)) {
            val name = raw.trim()
            if (name.isEmpty()) continue
            if (name.startsWith("http://") || name.startsWith("https://")) {
                out += name
                continue
            }
            val path = if (name.startsWith("/")) name else "$STATIC_DIR/$name"
            out += BASE_URL + path
            // 图标库里文件名带 .png；脚本配置里往往只写名称，补一次带后缀的候选。
            if (!name.substringAfterLast('/').contains('.')) out += BASE_URL + path + ".png"
        }
        return out.toList()
    }

    private fun download(urlString: String): ByteArray {
        val conn = URL(urlString).openConnection() as HttpURLConnection
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.requestMethod = "GET"
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code：$urlString")
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    private fun noteError(ref: IconRef, reason: String) {
        synchronized(lock) { lastErrors[ref.cacheKey] = reason }
        synchronized(lock) { failed += ref.cacheKey }
    }

    private fun label(ref: IconRef): String = ref.name.ifBlank { ref.id }
}

/**
 * 一次图标预拉取的结果：请求数、成功数、失败明细（名称 → 原因）。
 * 绑定脚本后直接展示给用户，避免「图标没拉到却毫无提示」。
 */
data class PreloadReport(
    val requested: Int,
    val loaded: Int,
    val failed: List<Pair<String, String>>
) {
    val isClean: Boolean get() = failed.isEmpty()

    /** 供界面/日志使用的一句话说明。 */
    fun describe(): String = when {
        requested == 0 -> "脚本未引用图标"
        failed.isEmpty() -> "图标 $loaded/$requested 个"
        else -> "图标 $loaded/$requested 个，失败 " +
            failed.joinToString("、") { (name, reason) -> "$name（$reason）" }
    }
}
