package com.pengxh.daily.app.mqtt

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.ByteArrayOutputStream

/**
 * 方案 5.5：长边限制 1280px、WebP q70，超过 128KB 按 128KB 切片。
 */
object MqttImageChunker {
    const val CHUNK_BYTES = 128 * 1024
    private const val MAX_EDGE = 1280
    private const val WEBP_QUALITY = 70

    data class ChunkedImage(
        val width: Int,
        val height: Int,
        val totalBytes: Int,
        val chunks: List<ByteArray>
    )

    fun chunkFile(path: String): ChunkedImage? {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        // 采样解码先把长边压到接近 1280，避免整张大图进内存
        val options = BitmapFactory.Options().apply {
            inSampleSize = calcInSampleSize(bounds.outWidth, bounds.outHeight)
        }
        val decoded = BitmapFactory.decodeFile(path, options) ?: return null

        val longEdge = maxOf(decoded.width, decoded.height)
        val scaled = if (longEdge > MAX_EDGE) {
            val ratio = MAX_EDGE.toFloat() / longEdge
            val w = (decoded.width * ratio).toInt().coerceAtLeast(1)
            val h = (decoded.height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(decoded, w, h, true)
        } else {
            decoded
        }

        val width = scaled.width
        val height = scaled.height
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }

        val bytes = ByteArrayOutputStream().use { out ->
            scaled.compress(format, WEBP_QUALITY, out)
            out.toByteArray()
        }
        if (scaled !== decoded) decoded.recycle()
        scaled.recycle()
        if (bytes.isEmpty()) return null
        val chunks = (0 until bytes.size step CHUNK_BYTES).map { start ->
            bytes.copyOfRange(start, minOf(start + CHUNK_BYTES, bytes.size))
        }
        return ChunkedImage(width, height, bytes.size, chunks)
    }

    private fun calcInSampleSize(width: Int, height: Int): Int {
        var sample = 1
        var longEdge = maxOf(width, height)
        while (longEdge / 2 >= MAX_EDGE) {
            longEdge /= 2
            sample *= 2
        }
        return sample
    }
}