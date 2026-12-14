package com.sakura.ubox.ocr

import android.media.Image

/**
 * 快手「自动重播」场景的视频播完检测。
 *
 * 不依赖 OCR 文字或无障碍节点，而是把画面（横向全宽、纵向中间 20%–80%）压成
 * 16×16 梯度 dHash 指纹（256 位，比较相邻像素亮度差，对压缩/亮度变化比 aHash 更稳）：
 * 视频循环回到开头时，当前帧指纹会和若干秒前记录过的开头帧高度相似；
 * 且需连续两帧都命中循环点才判「上一条播完一轮」（单帧命中按瞬时相似过滤）。
 *
 * 循环点判定有两条路径：强匹配（汉明距离 ≤ [STRONG_MATCH_DISTANCE]、锚点间隔
 * ≥ [STRONG_ANCHOR_MIN_AGE_MS]）让循环周期短于 4 秒的视频第一遍就能命中；
 * 常规匹配保留 4 秒锚点门槛，防同一镜头内相似画面误判。
 *
 * 线程分工（三线程流水线见 [ReplayPipeline]）：
 *  - 窗口侧 [record] / [clearWindow] 只允许帧线程（UBoxImageReader）调用：
 *    指纹的截取、写入 64 秒窗口与过期清理由同一线程完成；
 *  - 判定侧 [judge] / [resetJudge] 只允许判定线程（UBoxReplayDetect）调用；
 *  - [history] 双线程共享，用 synchronized 保护；其余状态各归各线程，
 *    跨线程读取的字段用 @Volatile 标注。
 */
class VideoEndDetector {

    private data class Frame(val timeMs: Long, val hash: LongArray)

    /** 64 秒指纹窗口：帧线程写入/清空，判定线程读取比对。 */
    private val history = ArrayDeque<Frame>()

    // ---------- 帧线程：窗口保存 / 清理 / 清空 ----------

    /** 上一帧指纹（帧线程本地，用于判断当前帧是否静止画面）。 */
    private var lastFpHash: LongArray? = null

    /** 窗口清空后第一帧的时间戳（帧线程写、其他线程读）：用于计算「本条视频已播多久」。 */
    @Volatile
    var videoStartMs = 0L
        private set

    /** 最近一次确认循环点时命中帧的锚点间隔（≈ 本条视频的循环周期）；判定线程写，0 表示未知。 */
    @Volatile
    var lastLoopPeriodMs = 0L

    /**
     * 帧线程：把帧指纹写入窗口并清理超出窗口的过期帧。
     * 静止帧不入窗（避免静态画面污染历史指纹）。
     */
    fun record(hash: LongArray, nowMs: Long) {
        if (videoStartMs == 0L) videoStartMs = nowMs
        val previous = lastFpHash
        lastFpHash = hash
        if (previous != null && hamming(hash, previous) <= STATIC_DISTANCE) return
        synchronized(history) {
            history.addLast(Frame(nowMs, hash))
            while (history.isNotEmpty() && nowMs - history.first().timeMs > HISTORY_WINDOW_MS) {
                history.removeFirst()
            }
        }
    }

    /** 帧线程：清空指纹窗口（完播判定完成后、上滑切换下一条前调用）。 */
    fun clearWindow() {
        synchronized(history) { history.clear() }
        lastFpHash = null
        videoStartMs = 0L
        lastLoopPeriodMs = 0L
    }

    // ---------- 判定线程：完播判定 ----------

    private var lastHash: LongArray? = null
    private var lastDetectMs = 0L
    /** 画面开始连续静止的时间戳；0 表示当前不在静止状态。 */
    private var staticSinceMs = 0L
    /** 首次命中循环点的帧的时间戳；0 表示无待确认候选。连续两帧命中才发 LOOP。 */
    private var loopCandidateMs = 0L

    /** 一帧的检测结果：无 / 循环点命中 / 连续静止超时（均视为完播）。 */
    enum class DetectResult { NONE, LOOP, STATIC_TIMEOUT }

    /**
     * 判定线程：判定当前帧是否命中循环点，或画面是否已连续静止超时。
     * 条件：
     * - 静止超时：与上一帧几乎一致且持续 ≥ [STATIC_TIMEOUT_MS]（广告页、静态片尾等）；
     * - 循环点强匹配：与间隔 ≥ [STRONG_ANCHOR_MIN_AGE_MS] 的某帧汉明距离 ≤ [STRONG_MATCH_DISTANCE]
     *   ——精确循环的帧几乎一致，无需 4 秒锚点，短周期视频第一遍即可判定；
     * - 循环点常规匹配：与 [MIN_ANCHOR_AGE_MS] 之前的某帧汉明距离 ≤ [MAX_HASH_DISTANCE]；
     *   两者都要求上一判定帧也命中循环点（两帧间隔 ≤ [LOOP_CONFIRM_MAX_GAP_MS]），
     *   过滤瞬时相似。
     */
    fun judge(hash: LongArray, nowMs: Long): DetectResult {
        val previous = lastHash
        lastHash = hash
        val isStatic = previous != null && hamming(hash, previous) <= STATIC_DISTANCE

        // 连续静止计时：静止帧出现时开始计时，画面一动就清零。
        if (isStatic) {
            if (staticSinceMs == 0L) staticSinceMs = nowMs
        } else {
            staticSinceMs = 0L
        }

        // 连续静止超过阈值视为完播（静态广告页 / 片尾）。
        if (staticSinceMs != 0L && nowMs - staticSinceMs >= STATIC_TIMEOUT_MS) {
            staticSinceMs = 0L
            lastDetectMs = nowMs
            loopCandidateMs = 0L
            return DetectResult.STATIC_TIMEOUT
        }

        // 循环点检测：静止帧不参与比对，避免同一镜头误判；待确认候选一并作废。
        if (isStatic) {
            loopCandidateMs = 0L
            return DetectResult.NONE
        }
        if (nowMs - lastDetectMs < MIN_DETECT_INTERVAL_MS) return DetectResult.NONE

        var matched = false
        var matchedAgeMs = 0L
        synchronized(history) {
            for (frame in history) {
                val age = nowMs - frame.timeMs
                // 间隔不足 STRONG_ANCHOR_MIN_AGE_MS 的帧跳过：相邻帧相似，两条路径都不参与比对。
                if (age < STRONG_ANCHOR_MIN_AGE_MS) continue
                val distance = hamming(hash, frame.hash)
                // 强匹配：精确循环帧几乎一致，短周期视频第一遍即可命中循环点
                // （否则要等 4 秒锚点成立，短视频得播到第 2~4 遍才被切走）。
                if (distance <= STRONG_MATCH_DISTANCE) {
                    matched = true
                    matchedAgeMs = age
                    break
                }
                // 常规匹配：保留 4 秒锚点门槛，防同一镜头内相似画面误判。
                if (age >= MIN_ANCHOR_AGE_MS && distance <= MAX_HASH_DISTANCE) {
                    matched = true
                    matchedAgeMs = age
                    break
                }
            }
        }
        if (!matched) {
            loopCandidateMs = 0L
            return DetectResult.NONE
        }
        // 首次命中只记候选；下一判定帧仍命中且间隔不过久才确认循环点。
        if (loopCandidateMs == 0L || nowMs - loopCandidateMs > LOOP_CONFIRM_MAX_GAP_MS) {
            loopCandidateMs = nowMs
            return DetectResult.NONE
        }
        loopCandidateMs = 0L
        lastDetectMs = nowMs
        lastLoopPeriodMs = matchedAgeMs
        return DetectResult.LOOP
    }

    /** 判定线程：丢弃判定状态（上滑切换视频后调用；指纹窗口由帧线程另行清空）。 */
    fun resetJudge() {
        lastHash = null
        lastDetectMs = 0L
        staticSinceMs = 0L
        loopCandidateMs = 0L
        lastLoopPeriodMs = 0L
    }

    private fun hamming(a: LongArray, b: LongArray): Int {
        var d = 0
        for (i in a.indices) d += java.lang.Long.bitCount(a[i] xor b[i])
        return d
    }

    /**
     * 从 Image 采样生成 16×16 梯度 dHash 指纹（256 位，帧线程调用）：
     * 横向全宽、纵向中间 20%–80%，采样 17×16 个灰度点，
     * 每行左像素比右像素亮记 1，否则记 0。
     */
    fun fingerprint(image: Image): LongArray? {
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val w = image.width
            val h = image.height

            // 横向取全宽（100%），纵向取中间 20%–80%（避开上下状态栏/评论条）。
            val x0 = 0
            val x1 = w - 1
            val y0 = (h * 0.20f).toInt()
            val y1 = (h * 0.80f).toInt()

            val grays = IntArray((GRID + 1) * GRID)
            var idx = 0
            var sum = 0
            for (gy in 0 until GRID) {
                val py = y0 + (y1 - y0) * gy / (GRID - 1)
                for (gx in 0 until GRID + 1) {
                    val px = x0 + (x1 - x0) * gx / GRID
                    val offset = py * rowStride + px * pixelStride
                    if (offset + 2 >= buffer.capacity()) return null
                    val r = buffer.get(offset).toInt() and 0xFF
                    val g = buffer.get(offset + 1).toInt() and 0xFF
                    val b = buffer.get(offset + 2).toInt() and 0xFF
                    val gray = (r * 299 + g * 587 + b * 114) / 1000
                    grays[idx++] = gray
                    sum += gray
                }
            }
            val avg = sum / grays.size
            if (avg < 12 || avg > 245) return null

            val hash = LongArray(HASH_WORDS)
            var bit = 0
            for (gy in 0 until GRID) {
                for (gx in 0 until GRID) {
                    val left = grays[gy * (GRID + 1) + gx]
                    val right = grays[gy * (GRID + 1) + gx + 1]
                    if (left > right) hash[bit ushr 6] = hash[bit ushr 6] or (1L shl (bit and 63))
                    bit++
                }
            }
            hash
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        /** dHash 网格：采样 (GRID+1)×GRID 个灰度点，生成 GRID×GRID = 256 位。 */
        private const val GRID = 16
        private const val HASH_WORDS = GRID * GRID / 64

        /** 256 位中允许不同的位数（越小越严格）。 */
        private const val MAX_HASH_DISTANCE = 40
        /** 强匹配距离：精确循环的帧几乎一致，≤ 该值即视为命中循环点（短周期视频自适应锚点）。 */
        private const val STRONG_MATCH_DISTANCE = 25
        /** 强匹配锚点最小间隔：间隔不足该值的帧按相邻帧相似跳过，不参与比对。 */
        private const val STRONG_ANCHOR_MIN_AGE_MS = 1_500L
        /** 少于 4 秒前的帧不作为循环锚点，避免同一镜头内误判。 */
        private const val MIN_ANCHOR_AGE_MS = 4_000L
        /** 两次「播完」判定最小间隔（2 秒）。 */
        private const val MIN_DETECT_INTERVAL_MS = 2_000L
        /** 历史窗口；短视频 64 秒足够覆盖一轮。 */
        private const val HISTORY_WINDOW_MS = 64_000L
        /** 连续静止多久视为完播（毫秒）。 */
        private const val STATIC_TIMEOUT_MS = 3_000L
        /** 与上一帧几乎一致视为静止画面（不参与循环指纹比对）。 */
        private const val STATIC_DISTANCE = 8
        /** 确认循环点的两帧之间最大间隔（毫秒）；超过则视为新一轮候选。 */
        private const val LOOP_CONFIRM_MAX_GAP_MS = 3_000L
    }
}