package com.omnimonitor.app.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object AppIconCache {
    private const val MAX_CACHE_BYTES = 8 * 1024 * 1024 // 8 MB hard cap
    private const val ICON_PX = 96

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            if (value.isRecycled) 1 else value.allocationByteCount.coerceAtLeast(1)
    }

    fun getCached(key: String): Bitmap? = cache.get(key)

    fun cacheSizeBytes(): Int = cache.size()

    suspend fun loadIcon(
        context: Context,
        packageName: String,
        preferMonochrome: Boolean = false
    ): Bitmap? = withContext(Dispatchers.IO) {
        val key = "$packageName:mono=$preferMonochrome"
        cache.get(key)?.let { return@withContext it }

        val drawable = runCatching { context.packageManager.getApplicationIcon(packageName) }.getOrNull()
            ?: return@withContext null

        val rendered = renderDrawableToBitmap(drawable, ICON_PX, preferMonochrome)
        cache.put(key, rendered)
        rendered
    }

    fun renderDrawableToBitmap(
        drawable: Drawable,
        sizePx: Int = ICON_PX,
        preferMonochrome: Boolean = false
    ): Bitmap {
        val safeSize = sizePx.coerceIn(16, 512)
        if (drawable is BitmapDrawable && drawable.bitmap != null && !preferMonochrome) {
            return Bitmap.createScaledBitmap(drawable.bitmap, safeSize, safeSize, true)
        }

        val bitmap = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            preferMonochrome &&
            drawable is AdaptiveIconDrawable &&
            drawable.monochrome != null
        ) {
            val mono = drawable.monochrome!!
            mono.setBounds(0, 0, safeSize, safeSize)
            mono.draw(canvas)
            return bitmap
        }

        drawable.setBounds(0, 0, safeSize, safeSize)
        drawable.draw(canvas)
        return bitmap
    }

    fun clear() {
        cache.evictAll()
    }
}
