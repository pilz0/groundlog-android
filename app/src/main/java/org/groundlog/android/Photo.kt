package org.groundlog.android

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal object Photos {
    const val GRID_SIZE = 600
    const val DETAIL_SIZE = 1600

    fun import(resolver: ContentResolver, uri: Uri): ByteArray {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) {
            "Choose an image from the system picker."
        }
        val bytes =
            resolver.openInputStream(uri)?.use { it.readBounded(24 * 1024 * 1024) }
                ?: throw IllegalArgumentException("The selected photo is unavailable.")
        val decoded =
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) {
                decoder,
                info,
                _ ->
                val w = info.size.width
                val h = info.size.height
                require(w > 0 && h > 0 && w.toLong() * h <= 100_000_000L) {
                    "Select a smaller image."
                }
                val scale = minOf(1.0, DETAIL_SIZE.toDouble() / maxOf(w, h))
                decoder.setTargetSize(
                    maxOf(1, (w * scale).roundToInt()),
                    maxOf(1, (h * scale).roundToInt()),
                )
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        return try {
            jpeg(decoded)
        } finally {
            decoded.recycle()
        }
    }

    fun sample(): ByteArray {
        val bitmap = Bitmap.createBitmap(640, 200, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                val p =
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.BLACK
                        textSize = 42f
                    }
                drawText("SAMPLE LABEL", 20f, 77f, p)
                drawText("Printed strength: 20 mg", 20f, 145f, p)
            }
            jpeg(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private fun jpeg(bitmap: Bitmap): ByteArray {
        val stream = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, stream)) {
            "Could not prepare the image."
        }
        return stream.toByteArray()
    }
}
