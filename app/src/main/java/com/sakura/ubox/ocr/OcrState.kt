package com.sakura.ubox.ocr

/**
 * 识别链路的全局状态：截屏/识别进行中、定时识别开关、视频完播标志、
 * 悬浮窗动画期间的取帧暂停。全部为内存态，不持久化。
 */
object OcrState {
    private val listeners = mutableListOf<() -> Unit>()

    @Volatile
    var isCapturing: Boolean = false
        private set

    /** 定时识别开关（内存态，不持久化）。 */
    @Volatile
    var isPeriodicEnabled: Boolean = false
        private set

    /** 授权成功后是否自动开启定时识别。 */
    @Volatile
    var requestPeriodicAfterAuth: Boolean = false

    /** 模型识别开关（内存态，不持久化）；与定时识别互斥。 */
    @Volatile
    var isModelEnabled: Boolean = false
        private set

    /** 授权成功后是否自动开启模型识别。 */
    @Volatile
    var requestModelAfterAuth: Boolean = false

    /** 本轮定时识别是否已判定「视频播完」。 */
    @Volatile
    var isVideoFinished: Boolean = false
        private set

    /**
     * 临时暂停取帧（悬浮窗展开/拖动动画期间置 true）。
     * 不通知监听器，避免动画期间额外触发 UI 重绘。
     */
    @Volatile
    var captureSuspended: Boolean = false
        private set

    fun setCaptureSuspended(value: Boolean) {
        captureSuspended = value
    }

    /**
     * 是否正在处理某一帧（OCR/画面指纹识别进行中）。
     * 高频变化，单独用 recognitionListeners 通知，不走开关状态的 notifyListeners，
     * 避免每帧都触发全量 UI 刷新。
     */
    @Volatile
    var isRecognizing: Boolean = false
        private set

    private val recognitionListeners = mutableListOf<() -> Unit>()

    fun setRecognizing(value: Boolean) {
        if (isRecognizing == value) return
        isRecognizing = value
        recognitionListeners.toList().forEach { it() }
    }

    fun addRecognitionListener(listener: () -> Unit) {
        recognitionListeners += listener
    }

    fun removeRecognitionListener(listener: () -> Unit) {
        recognitionListeners -= listener
    }

    fun setVideoFinished(value: Boolean) {
        if (isVideoFinished == value) return
        isVideoFinished = value
        notifyListeners()
    }

    fun setPeriodicEnabled(value: Boolean) {
        if (isPeriodicEnabled == value) return
        isPeriodicEnabled = value
        // 关闭定时识别时兜底清掉「识别中」：旧帧回调可能迟于停止指令到达，
        // 否则悬浮窗会一直停在中气泡的「识别中」（实际轮询已停止）。
        if (!value) setRecognizing(false)
        notifyListeners()
    }

    fun setModelEnabled(value: Boolean) {
        if (isModelEnabled == value) return
        isModelEnabled = value
        notifyListeners()
    }

    fun setCapturing(value: Boolean) {
        if (isCapturing == value) return
        isCapturing = value
        notifyListeners()
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    private fun notifyListeners() {
        listeners.toList().forEach { it() }
    }
}