package com.shixu.minibrowser.web

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal object SmallImage {
    fun limited(input: InputStream, limit: Int): ByteArray? {
        val output = ByteArrayOutputStream(minOf(limit, 8192))
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return output.toByteArray()
            if (n > limit - output.size()) return null
            output.write(buffer, 0, n)
        }
    }

    fun decode(bytes: ByteArray): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        val longest = maxOf(options.outWidth, options.outHeight)
        var sample = 1
        while (longest / sample > 384) sample *= 2
        options.inSampleSize = sample
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}
