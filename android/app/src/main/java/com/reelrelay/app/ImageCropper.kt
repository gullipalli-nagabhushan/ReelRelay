package com.reelrelay.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.max

/**
 * Centre-crops a downloaded photo to the shape chosen in the Images tab.
 *
 * The source is decoded with a sampling factor so a very large Instagram/8K
 * photo cannot exhaust the phone's memory. The result is a JPEG at up to
 * [MAX_EDGE] pixels on its longest side; "auto" never reaches this object, so
 * the original bytes are kept untouched unless a shape was requested.
 */
object ImageCropper {

    private const val TAG = "ReelRelayCrop"
    private const val MAX_EDGE = 4096
    private const val JPEG_QUALITY = 92
    private val SHAPES = setOf("landscape", "portrait", "square")

    fun isShape(shape: String): Boolean = shape.lowercase(Locale.US) in SHAPES

    fun crop(source: File, destination: File, shape: String): File? {
        val normalized = shape.lowercase(Locale.US)
        if (normalized !in SHAPES) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val rect = centreCrop(bounds.outWidth, bounds.outHeight, normalized)
        var sample = 1
        while (max(rect.width, rect.height) / (sample * 2) >= MAX_EDGE) sample *= 2

        val decoded = BitmapFactory.decodeFile(
            source.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null

        val cropped = runCatching {
            val factor = decoded.width.toDouble() / bounds.outWidth
            val left = (rect.left * factor).toInt().coerceIn(0, decoded.width - 1)
            val top = (rect.top * factor).toInt().coerceIn(0, decoded.height - 1)
            val width = (rect.width * factor).toInt().coerceIn(1, decoded.width - left)
            val height = (rect.height * factor).toInt().coerceIn(1, decoded.height - top)
            if (left == 0 && top == 0 && width == decoded.width && height == decoded.height) {
                decoded
            } else {
                Bitmap.createBitmap(decoded, left, top, width, height)
            }
        }.getOrElse { error ->
            Log.w(TAG, "Could not crop photo", error)
            decoded.recycle()
            return null
        }

        return try {
            FileOutputStream(destination).use { output ->
                if (!cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) {
                    return null
                }
            }
            destination.takeIf { it.isFile && it.length() > 0L }
        } catch (error: Throwable) {
            Log.w(TAG, "Could not write cropped photo", error)
            null
        } finally {
            if (cropped !== decoded) decoded.recycle()
            cropped.recycle()
        }
    }
}
