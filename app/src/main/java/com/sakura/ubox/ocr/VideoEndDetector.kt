package com.sakura.ubox.ocr

import android.media.Image

/**
 * 快手「自动重播」场景的视频播完检测。
 *
 * 不依赖 OCR 文字或无障碍节点，而是把画面（横向全宽、纵向中间 20%–80%）压成
 * 16×16 梯度 dHash 指纹（256 位，比较相邻像素亮度差，对压缩/亮度变化比 aHash 更稳）：
 * 视频循环回到开头时，当前帧指纹会和若干秒前记录过的开头帧高度相似；
 * 锚点比对路径要求 [LOOP_CONFIRM_MAX_GAP_MS] 内再次命中才确认循环点（单帧未命中
 * 不清除候选，兼容指纹漂移造成的间歇性命中），过滤瞬时相似。
 *
 * 循环点判定有三条路径：强匹配（汉明距离 ≤ [STRONG_MATCH_DISTANCE]、锚点间隔
 * ≥ [STRONG_ANCHOR_MIN_AGE_MS]）让循环周期短于 4 秒的视频第一遍就能命中；
 * 常规匹配保留 4 秒锚点门槛，防同一镜头内相似画面误判；周期扫描（[clusterScan]）
 * 在窗口内同一间隔聚出多对相似帧对时直接判循环——多对同间隔聚簇本身就是循环的
 * 强证据，不依赖「当前帧 vs 锚点帧」的单点比对，免疫单帧指纹漂移，也用于
 * 72 帧兜底前的分类标注。
 * 周期扫描分两档并带置信度门控：基础档（距离 ≤ [MAX_HASH_DISTANCE]）对短周期松散
 * 聚簇要求更多帧对——相似场景的指纹漂移多产生松散短周期聚簇（实测 2s/3 对/距离
 * 28-40 的聚簇均为误报），真短循环的距离紧致；宽松档（距离 ≤ [RELAXED_DISTANCE]、
 * ≥ [RELAXED_MIN_PAIRS] 对、周期 ≥ [RELAXED_MIN_PERIOD_MS]）捞回锚点路径判不出的
 * 漂移循环（实测距离 40-55 的 ≥4 对同间隔聚簇均为真循环漏判）。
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
     * 最近一次命中循环点（候选/确认）的判定诊断文案（距离/路径/锚点龄/窗口规模），
     * 仅用于写持久化日志定位「第 1 遍漏判」；判定线程写，其他线程读，故 @Volatile。
     */
    @Volatile
    var lastJudgeDiagnosis = ""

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
     *   前两条路径共用候选保持确认：首次命中只记候选，[LOOP_CONFIRM_MAX_GAP_MS] 内
     *   再次命中即确认循环点；单帧未命中不清除候选（指纹漂移会造成间歇性命中），
     *   候选只在间隔超龄后作废；
     * - 周期扫描：窗口内多对相似帧对（距离 ≤ [MAX_HASH_DISTANCE]、间隔 ≥
     *   [PERIOD_MIN_GAP_MS]）在同一间隔上聚出 ≥ [PERIOD_MIN_PAIRS] 对（跨度 ≤
     *   [PERIOD_CLUSTER_SPAN_MS]）时直接判循环，无需两帧确认；基础档结果还要过 [isTrustedCluster] 置信度门控（短周期松散聚簇需更多证据），未命中时再用宽松档（距离 ≤ [RELAXED_DISTANCE]、≥ [RELAXED_MIN_PAIRS] 对、周期 ≥ [RELAXED_MIN_PERIOD_MS]）扫一次，捞回指纹漂移的循环。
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
        var matchedDistance = -1
        var matchedStrong = false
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
                    matchedDistance = distance
                    matchedStrong = true
                    break
                }
                // 常规匹配：保留 4 秒锚点门槛，防同一镜头内相似画面误判。
                if (age >= MIN_ANCHOR_AGE_MS && distance <= MAX_HASH_DISTANCE) {
                    matched = true
                    matchedAgeMs = age
                    matchedDistance = distance
                    matchedStrong = false
                    break
                }
            }
        }
        if (matched) {
            val diagnosis = "距离${matchedDistance}/256，" +
                "${if (matchedStrong) "强匹配" else "常规匹配"}，" +
                "锚点龄${matchedAgeMs / 1000}s"
            // 首次命中只记候选；[LOOP_CONFIRM_MAX_GAP_MS] 内再次命中才确认循环点。
            if (loopCandidateMs == 0L || nowMs - loopCandidateMs > LOOP_CONFIRM_MAX_GAP_MS) {
                loopCandidateMs = nowMs
                lastJudgeDiagnosis = "$diagnosis（首次命中，待确认）"
            } else {
                loopCandidateMs = 0L
                lastDetectMs = nowMs
                lastLoopPeriodMs = matchedAgeMs
                lastJudgeDiagnosis = "$diagnosis（已确认）"
                return DetectResult.LOOP
            }
        } else if (loopCandidateMs != 0L && nowMs - loopCandidateMs > LOOP_CONFIRM_MAX_GAP_MS) {
            // 候选超龄作废：间隔内没有再命中，下次命中重新起算。
            loopCandidateMs = 0L
        }
        // 候选保持：单帧未命中不清除候选。两段循环之间指纹漂移时命中是间歇性的
        // （第 13 帧命中、第 14 帧未中、第 15 帧命中），旧逻辑一未命中就清候选，
        // 导致第 1 遍永远无法确认、要拖到第 2 遍；现在候选间隔内再命中即确认。

        // 周期扫描：第三条判定路径——窗口内同一间隔聚出多对相似帧对即判循环，
        // 无需两帧确认（多对同间隔聚簇本身就是循环的强证据，免疫单帧指纹漂移）。
        // 基础档（距离 ≤ [MAX_HASH_DISTANCE]）结果须过置信度门控：实测 2s/3 对之类的
        // 短周期松散聚簇多为漂移伪影（距离偏大、对数少），紧致簇才可信。
        val evidence = clusterScan(MAX_HASH_DISTANCE, PERIOD_MIN_PAIRS)
        if (evidence != null && isTrustedCluster(evidence)) {
            confirmClusterLoop(evidence, "周期扫描", nowMs)
            return DetectResult.LOOP
        }
        // 宽松档：距离放宽到 ≤ [RELAXED_DISTANCE]、要求更多帧对且周期 ≥ [RELAXED_MIN_PERIOD_MS]
        // ——捞回指纹漂移造成的循环漏判（实测兜底救援扫出的「周期扫描」全为距离 40-55 的真循环；
        // 2s 级松散聚簇是漂移伪影，被周期下限排除）。
        val relaxed = clusterScan(RELAXED_DISTANCE, RELAXED_MIN_PAIRS)
        if (relaxed != null && relaxed.periodMs >= RELAXED_MIN_PERIOD_MS) {
            confirmClusterLoop(relaxed, "周期扫描（宽松）", nowMs)
            return DetectResult.LOOP
        }
        return DetectResult.NONE
    }

    /** 周期扫描命中：写入判定状态与诊断文案（基础档 / 宽松档共用）。 */
    private fun confirmClusterLoop(evidence: PeriodEvidence, label: String, nowMs: Long) {
        loopCandidateMs = 0L
        lastDetectMs = nowMs
        lastLoopPeriodMs = evidence.periodMs
        lastJudgeDiagnosis = "$label：周期${evidence.periodMs / 1000}s，" +
            "${evidence.pairCount}对证据，距离${evidence.minDistance}-${evidence.maxDistance}"
    }

    /**
     * 基础档周期扫描的置信度门控：只信任紧致簇——距离 ≤ [STRONG_MATCH_DISTANCE]
     * （近乎精确匹配），或周期 > [SHORT_PERIOD_MS]（长周期不会漂出这种规律聚簇），
     * 或对数 ≥ [SHORT_PERIOD_MIN_PAIRS]（短周期也要足够多的证据对）。
     */
    private fun isTrustedCluster(e: PeriodEvidence): Boolean {
        if (e.maxDistance <= STRONG_MATCH_DISTANCE) return true
        if (e.periodMs > SHORT_PERIOD_MS) return true
        return e.pairCount >= SHORT_PERIOD_MIN_PAIRS
    }

    /** 判定线程：丢弃判定状态（上滑切换视频后调用；指纹窗口由帧线程另行清空）。 */
    fun resetJudge() {
        lastHash = null
        lastDetectMs = 0L
        staticSinceMs = 0L
        loopCandidateMs = 0L
        lastLoopPeriodMs = 0L
        lastJudgeDiagnosis = ""
    }

    /** 周期扫描的循环证据：同一间隔跨度内聚出的最密帧对簇。 */
    private class PeriodEvidence(
        /** 循环周期估计：簇内间隔中位数（毫秒）。 */
        val periodMs: Long,
        /** 簇内帧对数量。 */
        val pairCount: Int,
        /** 簇内帧对汉明距离的最小 / 最大值。 */
        val minDistance: Int,
        val maxDistance: Int,
    )

    /**
     * 判定线程（judge 的周期扫描路径）/ 帧线程（rescueScan 救援扫描）：收集窗口内
     * 间隔 ≥ [PERIOD_MIN_GAP_MS] 且汉明距离 ≤ maxDistance 的全部帧对，按间隔聚类
     * （间隔落在 [PERIOD_CLUSTER_SPAN_MS] 跨度内的帧对视为同一簇），返回证据最多的
     * 簇（周期 = 簇内间隔中位数）；最优簇不足 minPairs 对时返回 null。
     *
     * 原理：真循环必然在窗口里产生成批「相同间隔、彼此相似」的帧对（t 与 t+P、
     * t+1 与 t+P+1 …），而瞬时相似或同镜头相似画面只产生孤立的单对；同一间隔上
     * 聚出多对本身就是循环的强证据，且对「单帧指纹漂移」免疫——这正是锚点比对
     * 路径处理不了的「第 1 遍漏判」。窗口 ≤ 128 帧（500ms 节拍 × 64 秒）→ 至多约
     * 8000 帧对，每对一次 4×64bit popcount，判定线程开销可忽略。
     */
    private fun clusterScan(maxDistance: Int, minPairs: Int): PeriodEvidence? {
        synchronized(history) {
            if (history.size < 2) return null
            val frames = history.toList()
            val pairs = ArrayList<Pair<Long, Int>>()
            for (i in frames.indices) {
                for (j in i + 1 until frames.size) {
                    val gap = frames[j].timeMs - frames[i].timeMs
                    if (gap < PERIOD_MIN_GAP_MS) continue
                    val distance = hamming(frames[i].hash, frames[j].hash)
                    if (distance <= maxDistance) pairs.add(gap to distance)
                }
            }
            if (pairs.size < minPairs) return null
            pairs.sortBy { it.first }
            // 滑动窗口：找间隔全部落在 PERIOD_CLUSTER_SPAN_MS 跨度内、帧对最多的簇。
            var bestStart = 0
            var bestCount = 0
            for (i in pairs.indices) {
                var j = i
                while (j < pairs.size && pairs[j].first - pairs[i].first <= PERIOD_CLUSTER_SPAN_MS) j++
                if (j - i > bestCount) {
                    bestCount = j - i
                    bestStart = i
                }
            }
            if (bestCount < minPairs) return null
            val cluster = pairs.subList(bestStart, bestStart + bestCount)
            return PeriodEvidence(
                periodMs = cluster[cluster.size / 2].first,
                pairCount = bestCount,
                minDistance = cluster.minOf { it.second },
                maxDistance = cluster.maxOf { it.second },
            )
        }
    }

    /**
     * 帧线程：72 帧兜底触发前的宽松救援扫描——以 [RELAXED_DISTANCE] 跑 [clusterScan]，
     * 按证据强度写分类标注：聚出 ≥ [PERIOD_MIN_PAIRS] 对同间隔帧对 → 「疑似循环
     * （指纹漂移漏判）」；只有孤立少数对 → 「弱证据」；无帧对 → null（兜底按无循环
     * 处理）。只用于给兜底完播写分类标注，不参与判定。
     */
    fun rescueScan(): String? {
        val evidence = clusterScan(RELAXED_DISTANCE, 1) ?: return null
        return if (evidence.pairCount >= PERIOD_MIN_PAIRS) {
            "周期${evidence.periodMs / 1000}s，${evidence.pairCount}对证据，" +
                "距离${evidence.minDistance}-${evidence.maxDistance}/256，指纹漂移漏判"
        } else {
            "距离${evidence.minDistance}/256，间隔${evidence.periodMs / 1000}s，弱证据"
        }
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
        /**
         * 宽松档距离：判定路径周期扫描的第二档（≥ [RELAXED_MIN_PAIRS] 对且周期 ≥
         * [RELAXED_MIN_PERIOD_MS] 时直接判 LOOP，捞回距离 40-55 的指纹漂移循环），
         * 也是 72 帧兜底前救援扫描（[rescueScan]，只写分类标注）的扫描距离。
         */
        private const val RELAXED_DISTANCE = 55
        /** 周期扫描帧对的最小间隔（毫秒）：间隔不足的帧对按相邻相似帧处理，不参与聚类。 */
        private const val PERIOD_MIN_GAP_MS = 1_500L
        /** 周期扫描聚类跨度（毫秒）：间隔落在该跨度内的帧对视为同一簇；真循环的同周期帧对间隔密集聚簇。 */
        private const val PERIOD_CLUSTER_SPAN_MS = 2_000L
        /** 周期扫描判循环的最少帧对数：同一间隔聚出多对是循环的强证据，孤立的单对被过滤。 */
        private const val PERIOD_MIN_PAIRS = 3
        /** 短周期阈值（毫秒）：周期 ≤ 该值的松散聚簇（距离偏大且对数少）多为漂移伪影，须更多证据才信任。 */
        private const val SHORT_PERIOD_MS = 2_500L
        /** 短周期松散聚簇信任所需的最少帧对数（基础档置信度门控 [isTrustedCluster] 用）。 */
        private const val SHORT_PERIOD_MIN_PAIRS = 5
        /** 宽松档（判定路径）最少帧对数：实测 ≥4 对、距离 40-55 的聚簇均为真循环。 */
        private const val RELAXED_MIN_PAIRS = 4
        /** 宽松档最小周期（毫秒）：2s 级松散聚簇实测为相似场景漂移伪影，低于该周期不采信。 */
        private const val RELAXED_MIN_PERIOD_MS = 3_000L
        /** 强匹配锚点最小间隔：间隔不足该值的帧按相邻帧相似跳过，不参与比对。 */
        private const val STRONG_ANCHOR_MIN_AGE_MS = 1_500L
        /** 少于 4 秒前的帧不作为循环锚点，避免同一镜头内误判。 */
        private const val MIN_ANCHOR_AGE_MS = 4_000L
        /**
         * 两次「播完」判定最小间隔。500ms：与 500ms 取帧节拍一致，每帧都参与判定
         * （此前 600ms 配 1 秒节拍；更早的 2 秒门会把两帧确认拖后最多 2 秒，是第 1 遍
         * 循环点漏判、播到第 2 遍才被切走的主因之一），且仍有 [LOOP_CONFIRM_MAX_GAP_MS] 防瞬时相似。
         */
        private const val MIN_DETECT_INTERVAL_MS = 500L
        /** 历史窗口；短视频 64 秒足够覆盖一轮。纯时间裁剪、无帧数上限：500ms 节拍下 ≈128 帧。 */
        private const val HISTORY_WINDOW_MS = 64_000L
        /** 连续静止多久视为完播（毫秒）。 */
        private const val STATIC_TIMEOUT_MS = 3_000L
        /**
         * 与上一帧几乎一致视为静止画面（不参与循环指纹比对）。500ms 节拍下相邻帧
         * 运动量减半、更易相似，阈值从 8 收紧到 5：真冻结帧（广告页/片尾）距离 0-3，
         * 慢动作或缓漂场景 500ms 间隔通常仍 >5，不会误判静止。
         */
        private const val STATIC_DISTANCE = 5
        /** 确认循环点的两帧之间最大间隔（毫秒）；超过则视为新一轮候选。 */
        private const val LOOP_CONFIRM_MAX_GAP_MS = 3_000L
    }
}