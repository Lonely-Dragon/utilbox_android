package com.sakura.ubox.ocr

/**
 * 一条 OCR 识别结果：文字 + 它在屏幕上的包围盒（屏幕绝对像素坐标）。
 */
data class RecognizedText(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)