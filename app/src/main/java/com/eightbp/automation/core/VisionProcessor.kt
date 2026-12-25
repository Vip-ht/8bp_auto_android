package com.eightbp.automation.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc

class VisionProcessor(
    private val context: Context,
    private val threshold: Double = 0.7
) {
    private val templateCache = mutableMapOf<String, Mat>()

    init {
        OpenCVLoader.initLocal()
    }

    private fun loadTemplateBgr(assetPath: String): Mat? {
        templateCache[assetPath]?.let { return it }

        return try {
            context.assets.open(assetPath).use { input ->
                val bmp = BitmapFactory.decodeStream(input) ?: return null
                val rgba = Mat()
                val bgr = Mat()
                Utils.bitmapToMat(bmp, rgba)
                bmp.recycle()
                Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
                rgba.release()
                templateCache[assetPath] = bgr
                bgr
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Tìm kiếm templatePath (ví dụ "caches/Accept.png") trong screenBitmap.
     * roi: intArrayOf(x1, y1, x2, y2) để tối ưu tốc độ quét.
     * Trả về Pair(centerX, centerY) nếu maxVal >= threshold, ngược lại trả về null.
     */
    fun findTemplate(
        screenBitmap: Bitmap?,
        templatePath: String,
        roi: IntArray? = null
    ): Pair<Int, Int>? {
        if (screenBitmap == null) return null
        val template = loadTemplateBgr(templatePath) ?: return null

        val rgbaMat = Mat()
        val bgrMat = Mat()
        Utils.bitmapToMat(screenBitmap, rgbaMat)
        Imgproc.cvtColor(rgbaMat, bgrMat, Imgproc.COLOR_RGBA2BGR)
        rgbaMat.release()

        var searchArea: Mat? = null
        var result: Mat? = null
        try {
            val offsetX: Int
            val offsetY: Int

            if (roi != null && roi.size == 4) {
                val x1 = roi[0].coerceIn(0, bgrMat.cols())
                val y1 = roi[1].coerceIn(0, bgrMat.rows())
                val x2 = roi[2].coerceIn(0, bgrMat.cols())
                val y2 = roi[3].coerceIn(0, bgrMat.rows())
                val w = x2 - x1
                val h = y2 - y1
                if (w < template.cols() || h < template.rows()) {
                    return null
                }
                searchArea = bgrMat.submat(Rect(x1, y1, w, h))
                offsetX = x1
                offsetY = y1
            } else {
                if (bgrMat.cols() < template.cols() || bgrMat.rows() < template.rows()) {
                    return null
                }
                searchArea = bgrMat
                offsetX = 0
                offsetY = 0
            }

            result = Mat()
            Imgproc.matchTemplate(searchArea, template, result, Imgproc.TM_CCOEFF_NORMED)
            val mmr = Core.minMaxLoc(result)

            if (mmr.maxVal >= threshold) {
                val centerX = mmr.maxLoc.x.toInt() + offsetX + (template.cols() / 2)
                val centerY = mmr.maxLoc.y.toInt() + offsetY + (template.rows() / 2)
                return Pair(centerX, centerY)
            }
            return null
        } finally {
            result?.release()
            if (searchArea != null && searchArea !== bgrMat) {
                searchArea.release()
            }
            bgrMat.release()
        }
    }

    fun release() {
        templateCache.values.forEach { it.release() }
        templateCache.clear()
    }
}
