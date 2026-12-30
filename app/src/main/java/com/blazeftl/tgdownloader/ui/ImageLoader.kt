package com.blazeftl.tgdownloader.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.blazeftl.tgdownloader.Kind
import com.blazeftl.tgdownloader.Tg
import java.io.FileDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** Loads thumbnails and avatars through TDLib, decodes them downsampled and keeps them in memory. */
object ImageLoader {
    private const val RETRY_MS = 30_000L

    private val mem = object : LruCache<Int, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }
    private val failed = ConcurrentHashMap<Int, Long>()
    private val gate = Semaphore(6)

    private val savedMem = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun peekSaved(uri: String): Bitmap? = savedMem.get(uri)

    fun peek(id: Int): Bitmap? = if (id == 0) null else mem.get(id)

    fun clear() {
        mem.evictAll()
        failed.clear()
    }

    suspend fun load(id: Int, maxPx: Int): Bitmap? {
        if (id == 0) return null
        mem.get(id)?.let { return it }
        val t = failed[id]
        if (t != null && System.currentTimeMillis() - t < RETRY_MS) return null
        return gate.withPermit {
            val cached = mem.get(id)
            if (cached != null) {
                cached
            } else {
                val bmp = try {
                    val path = Tg.fetchFile(id)
                    if (path == null) null else withContext(Dispatchers.IO) { decode(path, maxPx) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (bmp != null) {
                    mem.put(id, bmp)
                    failed.remove(id)
                } else {
                    failed[id] = System.currentTimeMillis()
                }
                bmp
            }
        }
    }

    private fun decode(path: String, maxPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample(bounds, maxPx) })
    }

    private fun sample(bounds: BitmapFactory.Options, maxPx: Int): Int {
        var s = 1
        while (bounds.outWidth / (s * 2) >= maxPx && bounds.outHeight / (s * 2) >= maxPx) s *= 2
        return s
    }

    /** Loads a clear thumbnail straight from a saved file (image decode or video frame). */
    suspend fun loadSavedThumb(uri: String, kind: Kind, maxPx: Int): Bitmap? {
        if (uri.isBlank()) return null
        savedMem.get(uri)?.let { return it }
        val bmp = withContext(Dispatchers.IO) {
            runCatching {
                when (kind) {
                    Kind.PHOTO -> decodeImage(uri, maxPx)
                    Kind.VIDEO, Kind.ANIM -> decodeVideoFrame(uri, maxPx)
                    else -> null
                }
            }.getOrNull()
        }
        if (bmp != null) savedMem.put(uri, bmp)
        return bmp
    }

    private fun decodeImage(uri: String, maxPx: Int): Bitmap? =
        if (uri.startsWith("content://")) {
            Tg.app.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { pfd ->
                decodeFd(pfd.fileDescriptor, maxPx)
            }
        } else {
            decode(uri, maxPx)
        }

    private fun decodeFd(fd: FileDescriptor, maxPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFileDescriptor(fd, null, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        return BitmapFactory.decodeFileDescriptor(fd, null, BitmapFactory.Options().apply { inSampleSize = sample(bounds, maxPx) })
    }

    private fun decodeVideoFrame(uri: String, maxPx: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            if (uri.startsWith("content://")) retriever.setDataSource(Tg.app, Uri.parse(uri))
            else retriever.setDataSource(uri)
            val frame = retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxPx, maxPx)
                ?: retriever.frameAtTime
            if (frame != null && (frame.width > maxPx || frame.height > maxPx)) {
                val scale = maxPx.toFloat() / maxOf(frame.width, frame.height)
                Bitmap.createScaledBitmap(
                    frame,
                    (frame.width * scale).toInt().coerceAtLeast(1),
                    (frame.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                frame
            }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}

/** Real image for a TDLib file id, null until loaded (or when there is none). */
@Composable
fun rememberRemoteImage(fileId: Int, maxPx: Int): State<ImageBitmap?> {
    val state = remember(fileId) { mutableStateOf(ImageLoader.peek(fileId)?.asImageBitmap()) }
    LaunchedEffect(fileId) {
        if (fileId != 0 && state.value == null) {
            state.value = ImageLoader.load(fileId, maxPx)?.asImageBitmap()
        }
    }
    return state
}

/** Clear thumbnail loaded from a saved file (image/video), null until loaded. */
@Composable
fun rememberSavedThumb(uri: String, kind: Kind, maxPx: Int): State<ImageBitmap?> {
    val state = remember(uri) { mutableStateOf(ImageLoader.peekSaved(uri)?.asImageBitmap()) }
    LaunchedEffect(uri, kind) {
        if (uri.isNotBlank() && state.value == null) {
            state.value = ImageLoader.loadSavedThumb(uri, kind, maxPx)?.asImageBitmap()
        }
    }
    return state
}
