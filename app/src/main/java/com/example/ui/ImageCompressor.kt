package com.example.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class PreparedImageAttachment(
    val displayName: String,
    val originalBytes: ByteArray,
    val thumbBytes: ByteArray,
)

object ImageCompressor {
    suspend fun prepareFromUri(
        context: Context,
        uri: Uri,
        maxSide: Int = 400,
        jpegQuality: Int = 60,
    ): PreparedImageAttachment? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val originalBytes = resolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return@withContext null
        if (originalBytes.isEmpty()) return@withContext null

        val name = queryDisplayName(context, uri) ?: "photo_${System.currentTimeMillis()}.jpg"
        val thumbBytes = compressThumbnail(originalBytes, maxSide, jpegQuality) ?: originalBytes

        PreparedImageAttachment(
            displayName = name,
            originalBytes = originalBytes,
            thumbBytes = thumbBytes,
        )
    }

    private fun compressThumbnail(
        rawBytes: ByteArray,
        maxSide: Int,
        jpegQuality: Int,
    ): ByteArray? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return null

            var sampleSize = 1
            while (max(width / sampleSize, height / sampleSize) > maxSide * 2) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
                ?: return null

            val scale = min(1f, maxSide.toFloat() / max(decoded.width, decoded.height).toFloat())
            val targetW = max(1, (decoded.width * scale).roundToInt())
            val targetH = max(1, (decoded.height * scale).roundToInt())

            val scaled = if (targetW != decoded.width || targetH != decoded.height) {
                Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                    if (it != decoded) decoded.recycle()
                }
            } else {
                decoded
            }

            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
            scaled.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
