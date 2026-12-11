package com.sakura.ubox.ocr

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import com.sakura.ubox.util.StateLog

/**
 * 快手重播「完播判定 → 清空帧窗口 → 上滑」流水线，三条线程各司其职：
 *
 *  1. 帧线程（UBoxImageReader，见 ScreenCaptureManager）：视频帧的截取、指纹写入
 *     [VideoEndDetector] 的 64 秒窗口与过期清理都在这条线程上完成；写入窗口后把
 *     帧指纹发给判定线程（[submitForJudge]）。
 *  2. 判定线程（UBoxReplayDetect）：只做完了判定（循环点 / 连续静止超时）；
 *     判定命中则发信号给帧线程（[onDetectionFinished] 回调在判定线程执行，
 *     由调用方转投帧线程清窗口）。
 *  3. 帧线程收到信号后清空指纹窗口，再发信号给动作线程（[signalSwipeUp]）。
 *  4. 动作线程（UBoxReplayAction）：收到信号后立即执行上滑切换下一条
 *     （[onSwipeUp] 回调在动作线程执行）。
 */
class ReplayPipeline(
    private val context: Context,
    private val detector: VideoEndDetector,
    /** 判定线程上回调：完了判定命中（循环点 / 静止超时）。 */
    private val onDetectionFinished: () -> Unit,
    /** 动作线程上回调：执行上滑操作。 */
    private val onSwipeUp: () -> Unit,
) {

    private val detectThread = HandlerThread("UBoxReplayDetect").apply { start() }
    private val detectHandler = Handler(detectThread.looper)

    private val actionThread = HandlerThread("UBoxReplayAction").apply { start() }
    private val actionHandler = Handler(actionThread.looper)

    /** 帧线程调用：帧指纹已写入窗口，发给判定线程做完了判定。 */
    fun submitForJudge(hash: LongArray, nowMs: Long) {
        detectHandler.post {
            val t0 = SystemClock.elapsedRealtime()
            val result = detector.judge(hash, nowMs)
            val costMs = SystemClock.elapsedRealtime() - t0
            Log.d(TAG, "judge cost=${costMs}ms result=$result")
            judgeCostSumMs += costMs
            if (costMs > judgeCostMaxMs) judgeCostMaxMs = costMs
            judgeCount++
            if (judgeCount >= JUDGE_STATS_INTERVAL) {
                runCatching {
                    StateLog.log(
                        context,
                        "判定耗时统计：近 $judgeCount 次平均 ${judgeCostSumMs / judgeCount}ms，最大 ${judgeCostMaxMs}ms",
                    )
                }
                judgeCount = 0
                judgeCostSumMs = 0
                judgeCostMaxMs = 0
            }
            if (result != VideoEndDetector.DetectResult.NONE) {
                onDetectionFinished()
            }
        }
    }

    /** 帧线程调用（指纹窗口已清空）：发信号给动作线程，立即上滑。 */
    fun signalSwipeUp() {
        actionHandler.post(swipeRunnable)
    }

    /** 丢弃尚未执行的上滑（停止定时识别 / 服务销毁时调用）。 */
    fun cancelPendingSwipeUp() {
        actionHandler.removeCallbacks(swipeRunnable)
    }

    /** 丢弃判定线程的旧状态（上滑切换视频后调用，在判定线程执行）。 */
    fun resetJudgeState() {
        detectHandler.post { detector.resetJudge() }
    }

    /** 关停判定线程与动作线程（仅服务销毁时调用）。 */
    fun shutdown() {
        detectHandler.removeCallbacksAndMessages(null)
        actionHandler.removeCallbacksAndMessages(null)
        detectThread.quitSafely()
        actionThread.quitSafely()
    }

    private val swipeRunnable = Runnable { onSwipeUp() }

    /** 仅判定线程访问：judge 计时统计，每满 [JUDGE_STATS_INTERVAL] 次写一条持久化日志后清零。 */
    private var judgeCount = 0
    private var judgeCostSumMs = 0L
    private var judgeCostMaxMs = 0L

    private companion object {
        private const val TAG = "ReplayPipeline"

        /** 每 N 次判定写一条「判定耗时统计」持久化日志。 */
        private const val JUDGE_STATS_INTERVAL = 30
    }
}
