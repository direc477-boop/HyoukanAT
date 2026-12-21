package tachiyomi.domain.translation.pools

import android.graphics.Bitmap
import android.graphics.Color
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class BitmapPool private constructor(
    private val config: Bitmap.Config,
    private val maxPoolSizePerSize: Int,
    private val maxTotalPoolSize: Int,
) {
    private val pools = LinkedHashMap<String, ArrayDeque<Bitmap>>()
    private val lruOrder = ArrayDeque<String>()
    private val totalPoolSize = AtomicInteger(0)
    private val poolLock = ReentrantLock()

    private val maxRetainedBitmapBytes = if (config == Bitmap.Config.ALPHA_8) {
        16L * 1024L * 1024L
    } else {
        32L * 1024L * 1024L
    }

    companion object {
        private val instanceARGB_8888 = BitmapPool(Bitmap.Config.ARGB_8888, 3, 12)
        private val instanceALPHA_8 = BitmapPool(Bitmap.Config.ALPHA_8, 5, 20)

        fun getARGB8888(width: Int, height: Int): Bitmap = instanceARGB_8888.get(width, height)

        fun putARGB8888(bitmap: Bitmap) = instanceARGB_8888.put(bitmap)

        fun getALPHA8(width: Int, height: Int): Bitmap = instanceALPHA_8.get(width, height)

        fun putALPHA8(bitmap: Bitmap) = instanceALPHA_8.put(bitmap)

        fun releaseAll() {
            instanceARGB_8888.releaseAll()
            instanceALPHA_8.releaseAll()
        }
    }

    fun get(width: Int, height: Int): Bitmap {
        val sizeKey = "${width}x$height"

        return poolLock.withLock {
            val pool = pools[sizeKey]
            while (pool != null && pool.isNotEmpty()) {
                val candidate = pool.removeFirst()
                totalPoolSize.decrementAndGet()
                lruOrder.remove(sizeKey)
                if (pool.isEmpty()) {
                    pools.remove(sizeKey)
                }
                if (!candidate.isRecycled && candidate.isMutable && candidate.width == width && candidate.height == height) {
                    candidate.eraseColor(Color.TRANSPARENT)
                    return@withLock candidate
                }
            }
            createBitmap(width, height)
        }
    }

    fun put(bitmap: Bitmap) {
        if (bitmap.isRecycled || !bitmap.isMutable) return
        val sizeKey = "${bitmap.width}x${bitmap.height}"

        poolLock.withLock {
            if (estimatedBytes(bitmap) > maxRetainedBitmapBytes) {
                bitmap.recycle()
                return@withLock
            }

            // Evict oldest pooled bitmap (LRU) instead of permanently starving fixed-size tensors.
            while (totalPoolSize.get() >= maxTotalPoolSize && lruOrder.isNotEmpty()) {
                val oldestKey = lruOrder.removeFirst()
                val oldestQueue = pools[oldestKey]
                val evicted = oldestQueue?.removeFirstOrNull()
                if (oldestQueue != null && oldestQueue.isEmpty()) {
                    pools.remove(oldestKey)
                }
                if (evicted != null) {
                    totalPoolSize.decrementAndGet()
                    if (!evicted.isRecycled) evicted.recycle()
                }
            }

            val pool = pools.getOrPut(sizeKey) { ArrayDeque() }
            if (pool.size < maxPoolSizePerSize) {
                pool.addLast(bitmap)
                lruOrder.addLast(sizeKey)
                totalPoolSize.incrementAndGet()
            } else {
                bitmap.recycle()
            }
        }
    }

    fun releaseAll() {
        poolLock.withLock {
            pools.values.forEach { queue ->
                while (queue.isNotEmpty()) {
                    val bmp = queue.removeFirst()
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
            pools.clear()
            lruOrder.clear()
            totalPoolSize.set(0)
        }
    }

    private fun createBitmap(width: Int, height: Int): Bitmap {
        return Bitmap.createBitmap(width, height, config)
    }

    private fun estimatedBytes(bitmap: Bitmap): Long {
        val bytesPerPixel = when (bitmap.config) {
            Bitmap.Config.ALPHA_8 -> 1L
            Bitmap.Config.RGB_565, Bitmap.Config.ARGB_4444 -> 2L
            else -> 4L
        }
        return bitmap.width.toLong() * bitmap.height.toLong() * bytesPerPixel
    }
}
