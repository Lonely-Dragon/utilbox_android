// Copyright (c) 2026 PaddlePaddle Authors. All Rights Reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.paddle.ocr.engine

import android.content.Context
import android.graphics.Bitmap
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.model.ModelConfig
import com.paddle.ocr.model.OCRError
import com.paddle.ocr.model.OCRResult
import com.paddle.ocr.postprocess.BoxSorter
import com.paddle.ocr.postprocess.QuadTextCrop
import com.paddle.ocr.util.BitmapUtils

class OCREngine(
    context: Context,
    private val config: PaddleOCRConfig,
    engineConfig: EngineConfig,
    detModelAsset: String = "models/det/inference.onnx",
    recModelAsset: String = "models/rec/inference.onnx",
    recConfigAsset: String = "models/rec/inference.yml",
) {
    private val ortManager = ORTSessionManager(context, engineConfig)
    private val detectionEngine: DetectionEngine
    private val recognitionEngine: RecognitionEngine
    val coldLoadTimeMs: Long get() = ortManager.coldLoadTimeMs

    init {
        val configured = try {
            ortManager.loadModels(detModelAsset, recModelAsset)
            val recModelConfig = ModelConfig.parse(context, recConfigAsset)
            recModelConfig
        } catch (t: Throwable) {
            ortManager.release()
            throw t
        }
        detectionEngine = DetectionEngine(ortManager, config)
        recognitionEngine = RecognitionEngine(ortManager, configured.characterList)
    }

    fun run(bitmap: Bitmap): OCREngineResult {
        val srcMat = BitmapUtils.bitmapToBGRMat(bitmap)
        return runWithOwnedMat(srcMat)
    }

    fun run(imageBytes: ByteArray): OCREngineResult {
        val srcMat = BitmapUtils.imdecodeBGR(imageBytes)
        if (srcMat.empty()) {
            srcMat.release()
            throw OCRError.InvalidImage()
        }
        return runWithOwnedMat(srcMat)
    }

    private fun runWithOwnedMat(srcMat: org.opencv.core.Mat): OCREngineResult {
        return try {
            run(srcMat)
        } finally {
            srcMat.release()
        }
    }

    private fun run(srcMat: org.opencv.core.Mat): OCREngineResult {
        val totalStart = System.currentTimeMillis()
        val detResult = detectionEngine.detect(srcMat)
        val boxes = detResult.boxes

        if (boxes.isEmpty()) {
            val elapsed = System.currentTimeMillis() - totalStart
            return OCREngineResult(
                results = emptyList(),
                detectionTimeMs = detResult.timeMs,
                recognitionTimeMs = 0,
                totalTimeMs = elapsed,
                lineCount = 0,
                detPreprocessMs = detResult.preprocessMs,
                detInferenceMs = detResult.inferenceMs,
                detPostprocessMs = detResult.postprocessMs,
                detInputShape = detResult.inputShape,
                coldLoadTimeMs = ortManager.coldLoadTimeMs,
            )
        }

        // 2. Sort boxes, then drop boxes that cannot be button/list text:
        //    过矮的单字噪声和超宽长条（聊天、跑马灯）每个都要跑一次 rec，代价很高。
        val sortedBoxes = BoxSorter.sortInReadingOrder(boxes).filter { box ->
            var left = Float.MAX_VALUE
            var top = Float.MAX_VALUE
            var right = -Float.MAX_VALUE
            var bottom = -Float.MAX_VALUE
            for (p in box.points) {
                left = minOf(left, p.x)
                top = minOf(top, p.y)
                right = maxOf(right, p.x)
                bottom = maxOf(bottom, p.y)
            }
            val w = right - left
            val h = bottom - top
            h >= MIN_BOX_HEIGHT_PX && w > 0f && w / h <= MAX_REC_ASPECT
        }
        if (sortedBoxes.size != boxes.size) {
            android.util.Log.d(
                "OCREngine",
                "rec box filter: ${boxes.size} -> ${sortedBoxes.size}"
            )
        }

        // 3. Crop and recognize text regions
        var totalRecPreMs = 0L
        var totalRecInfMs = 0L
        var totalRecPostMs = 0L
        var totalRecMs = 0L
        val allResults = mutableListOf<OCRResult>()
        val recInputShapes = mutableListOf<List<Int>>()
        val perLineRecMs = mutableListOf<Long>()
        val batchSize = config.recBatchSize.coerceAtLeast(1)

        var i = 0
        while (i < sortedBoxes.size) {
            val batchCrops = mutableListOf<org.opencv.core.Mat>()
            val batchBoxIndices = mutableListOf<Int>()
            var next = i
            var minAspect = Double.MAX_VALUE
            var maxAspect = 0.0
            while (next < sortedBoxes.size && batchCrops.size < batchSize) {
                val crop = QuadTextCrop.crop(srcMat, sortedBoxes[next])
                if (crop.rows() > 0 && crop.cols() > 0) {
                    // 同一批内所有 crop 会被 pad 到最宽的那个宽度，宽高比差异过大时
                    // 窄的 crop 会白白填充大片区域，反而比逐条推理更慢。超过 2 倍就另起一批。
                    val aspect = crop.cols().toDouble() / crop.rows()
                    val nextMin = minOf(minAspect, aspect)
                    val nextMax = maxOf(maxAspect, aspect)
                    if (batchCrops.isNotEmpty() && nextMax / nextMin > MAX_BATCH_ASPECT_RATIO) {
                        crop.release()
                        break
                    }
                    minAspect = nextMin
                    maxAspect = nextMax
                    batchCrops.add(crop)
                    batchBoxIndices.add(next)
                } else {
                    crop.release()
                }
                next++
            }

            try {
                if (batchCrops.isNotEmpty()) {
                    val batchResult = recognitionEngine.recognize(batchCrops)
                    totalRecPreMs += batchResult.preprocessMs
                    totalRecInfMs += batchResult.inferenceMs
                    totalRecPostMs += batchResult.postprocessMs
                    totalRecMs += batchResult.timeMs
                    recInputShapes.add(batchResult.inputShape)
                    if (batchSize == 1) {
                        perLineRecMs.add(batchResult.timeMs)
                    }

                    // 防御：输出 batch 维度与送入的 crop 数不一致时（模型/尺寸异常）只取交集，
                    // 避免 IndexOutOfBounds 把整帧识别结果全丢掉。
                    val resultCount = minOf(batchResult.texts.size, batchBoxIndices.size)
                    if (resultCount != batchResult.texts.size) {
                        android.util.Log.w(
                            "OCREngine",
                            "rec batch mismatch: crops=${batchBoxIndices.size} texts=${batchResult.texts.size} shape=${batchResult.inputShape}"
                        )
                    }
                    for (j in 0 until resultCount) {
                        val boxIdx = batchBoxIndices[j]
                        val (text, confidence) = batchResult.texts[j]
                        if (confidence >= config.recScoreThresh) {
                            allResults.add(
                                OCRResult(
                                    box = sortedBoxes[boxIdx],
                                    text = text,
                                    confidence = confidence,
                                )
                            )
                        }
                    }
                }
            } finally {
                batchCrops.forEach { it.release() }
            }
            i = next
        }

        if (recInputShapes.isNotEmpty()) {
            android.util.Log.d(
                "OCREngine",
                "rec batches=${recInputShapes.size} shapes=" +
                    recInputShapes.take(8).joinToString(",") { "${it[0]}x${it[3]}" }
            )
        }

        val totalElapsed = System.currentTimeMillis() - totalStart
        val pipelineOverhead = totalElapsed - detResult.timeMs - totalRecMs

        return OCREngineResult(
            results = allResults,
            detectionTimeMs = detResult.timeMs,
            recognitionTimeMs = totalRecMs,
            totalTimeMs = totalElapsed,
            lineCount = allResults.size,
            detPreprocessMs = detResult.preprocessMs,
            detInferenceMs = detResult.inferenceMs,
            detPostprocessMs = detResult.postprocessMs,
            recPreprocessMs = totalRecPreMs,
            recInferenceMs = totalRecInfMs,
            recPostprocessMs = totalRecPostMs,
            pipelineOverheadMs = pipelineOverhead,
            coldLoadTimeMs = ortManager.coldLoadTimeMs,
            detInputShape = detResult.inputShape,
            recInputShapes = recInputShapes,
            perLineRecMs = perLineRecMs,
        )
    }

    fun release() {
        ortManager.release()
    }

    private companion object {
        /** 同一 rec batch 内允许的最大宽高比差异，超过就另起一批。 */
        const val MAX_BATCH_ASPECT_RATIO = 1.5
        /** 原图坐标下低于该高度的框视为噪声（整屏 1440 高时正文字高约 20~60px）。 */
        const val MIN_BOX_HEIGHT_PX = 10f
        /** 宽高比上限：rec 输入高 48，比例 20 正好对应 960 宽，超过不再缩宽而是丢弃。 */
        const val MAX_REC_ASPECT = 20f
    }
}
