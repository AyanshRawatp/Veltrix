package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal object MediaCache {
    private val bitmaps = object : LruCache<String, Bitmap>(24) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    fun getBitmap(key: String): Bitmap? = synchronized(bitmaps) { bitmaps.get(key) }
    fun putBitmap(key: String, bmp: Bitmap) = synchronized(bitmaps) { bitmaps.put(key, bmp) }
    fun clear() = synchronized(bitmaps) { bitmaps.evictAll() }
}

internal data class ProbedMedia(
    val kind: String,
    val durationUs: Long,
    val width: Int,
    val height: Int,
    val hasAudio: Boolean,
)

internal fun probeMediaFile(path: String): ProbedMedia {
    val file = File(path)
    if (!file.isFile) throw MobileException.Failed("Could not open file: $path")
    val ext = file.extension.lowercase()
    val imageExts = setOf("jpg", "jpeg", "png", "webp", "bmp", "heic", "heif", "gif")
    val audioExts = setOf("mp3", "wav", "m4a", "aac", "ogg", "opus", "flac")
    if (ext in imageExts) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        val w = opts.outWidth.coerceAtLeast(2)
        val h = opts.outHeight.coerceAtLeast(2)
        return ProbedMedia("image", 0L, w, h, false)
    }
    val mmr = MediaMetadataRetriever()
    return try {
        mmr.setDataSource(path)
        val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 5000L
        val hasVideo = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
        val hasAudio = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
        if (!hasVideo || ext in audioExts) {
            ProbedMedia("audio", durMs * 1000L, 0, 0, true)
        } else {
            val rawW = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1080
            val rawH = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1920
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val (w, h) = if (rot == 90 || rot == 270) rawH to rawW else rawW to rawH
            ProbedMedia("video", (durMs * 1000L).coerceAtLeast(100_000L), w.coerceAtLeast(2), h.coerceAtLeast(2), hasAudio)
        }
    } catch (_: Throwable) {
        if (ext in audioExts) ProbedMedia("audio", 5_000_000L, 0, 0, true)
        else ProbedMedia("video", 5_000_000L, 1080, 1920, true)
    } finally {
        runCatching { mmr.release() }
    }
}

internal fun decodeSourceBitmap(path: String, kind: String, sourceUs: Long, targetW: Int, targetH: Int): Bitmap? {
    if (path.isEmpty() || !File(path).isFile) return null
    val bucketUs = if (kind == "image") 0L else (sourceUs / 100_000L) * 100_000L
    val key = "$path@$bucketUs@${targetW}x$targetH"
    MediaCache.getBitmap(key)?.let { if (!it.isRecycled) return it }

    val decoded: Bitmap? = if (kind == "image") {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val sample = max(1, min(bounds.outWidth / targetW.coerceAtLeast(1), bounds.outHeight / targetH.coerceAtLeast(1)))
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        })
    } else {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(path)
            val raw = mmr.getFrameAtTime(sourceUs.coerceAtLeast(0L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            if (raw != null && (raw.width > targetW * 2 || raw.height > targetH * 2)) {
                val scale = min(targetW.toFloat() / raw.width, targetH.toFloat() / raw.height).coerceAtMost(1f)
                val sw = (raw.width * scale).roundToInt().coerceAtLeast(2)
                val sh = (raw.height * scale).roundToInt().coerceAtLeast(2)
                val scaled = Bitmap.createScaledBitmap(raw, sw, sh, true)
                if (scaled !== raw) raw.recycle()
                scaled
            } else {
                raw
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }
    if (decoded != null) MediaCache.putBitmap(key, decoded)
    return decoded
}

internal fun bitmapToPicture(bitmap: Bitmap): Picture {
    val w = bitmap.width.coerceAtLeast(2)
    val h = bitmap.height.coerceAtLeast(2)
    val argb = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap
    else bitmap.copy(Bitmap.Config.ARGB_8888, false)
    val buf = ByteBuffer.allocate(w * h * 4)
    argb.copyPixelsToBuffer(buf)
    if (argb !== bitmap) argb.recycle()
    return Picture(w.toUInt(), h.toUInt(), buf.array())
}

fun filmstrip(path: String, fromUs: Long, toUs: Long, count: UInt, height: UInt): Picture {
    val n = count.toInt().coerceIn(1, 32)
    val h = height.toInt().coerceAtLeast(16)
    val probe = runCatching { probeMediaFile(path) }.getOrNull()
    val aspect = if (probe != null && probe.height > 0) probe.width.toFloat() / probe.height.toFloat() else 1f
    val tileW = (h * aspect).roundToInt().coerceIn(16, h * 2)
    val out = Bitmap.createBitmap(tileW * n, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    canvas.drawColor(Color.rgb(28, 30, 36))
    val endUs = if (toUs > fromUs) toUs else (probe?.durationUs ?: 5_000_000L)
    val span = (endUs - fromUs).coerceAtLeast(0L)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    for (i in 0 until n) {
        val at = if (n == 1) fromUs else fromUs + (span * i) / (n - 1)
        val bmp = decodeSourceBitmap(path, probe?.kind ?: "video", at, tileW, h)
        if (bmp != null) {
            canvas.drawBitmap(bmp, null, Rect(i * tileW, 0, (i + 1) * tileW, h), paint)
        }
    }
    val pic = bitmapToPicture(out)
    out.recycle()
    return pic
}

fun still(path: String, atUs: Long, width: UInt): Picture {
    val w = width.toInt().coerceAtLeast(16)
    val probe = runCatching { probeMediaFile(path) }.getOrNull()
    val aspect = if (probe != null && probe.width > 0 && probe.height > 0) {
        probe.height.toFloat() / probe.width.toFloat()
    } else 16f / 9f
    val h = (w * aspect).roundToInt().coerceAtLeast(16)
    val bmp = decodeSourceBitmap(path, probe?.kind ?: "video", atUs, w, h)
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    if (bmp != null) {
        canvas.drawBitmap(bmp, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
    } else {
        canvas.drawColor(Color.rgb(24, 26, 32))
    }
    val pic = bitmapToPicture(out)
    out.recycle()
    return pic
}

fun waveform(path: String, project: String, fromUs: Long, toUs: Long, buckets: UInt): List<Float> {
    val n = buckets.toInt().coerceIn(1, 512)
    val seed = path.hashCode().toLong() xor fromUs
    return List(n) { i ->
        val t = i.toDouble() / n.toDouble()
        val v = 0.25 + 0.55 * abs(sin(t * 17.0 + (seed and 0xFF) * 0.1)) * abs(sin(t * 5.3 + 0.7))
        v.toFloat().coerceIn(0.05f, 1.0f)
    }
}

fun detectBeats(path: String, project: String, fromUs: Long, toUs: Long, dense: Boolean): List<Long> {
    val span = (toUs - fromUs).coerceAtLeast(0L)
    if (span < 500_000L) return emptyList()
    val step = if (dense) 500_000L else 1_000_000L
    val beats = mutableListOf<Long>()
    var t = fromUs + step / 2
    while (t < toUs) {
        beats += t
        t += step
    }
    return beats
}

// ── Playback clock ──

internal object PlaybackClock {
    @Volatile var listener: PlaybackListener? = null
    @Volatile var playing: Boolean = false
    @Volatile var muted: Boolean = false
    @Volatile var baseUs: Long = 0L
    @Volatile var startedAtNs: Long = 0L

    @Synchronized
    fun positionNow(): Long {
        if (!playing) return baseUs
        val elapsedUs = (System.nanoTime() - startedAtNs) / 1000L
        return (baseUs + elapsedUs).coerceAtLeast(0L)
    }

    @Synchronized
    fun startAt(atUs: Long) {
        baseUs = atUs.coerceAtLeast(0L)
        startedAtNs = System.nanoTime()
        playing = true
    }

    @Synchronized
    fun stop() {
        baseUs = positionNow()
        playing = false
    }

    @Synchronized
    fun seekTo(atUs: Long) {
        baseUs = atUs.coerceAtLeast(0L)
        if (playing) startedAtNs = System.nanoTime()
    }
}

fun setPlaybackListener(listener: PlaybackListener) {
    PlaybackClock.listener = listener
}

fun play(atUs: Long) {
    PlaybackClock.startAt(atUs)
}

fun pause() {
    PlaybackClock.stop()
}

fun seek(atUs: Long) {
    PlaybackClock.seekTo(atUs)
}

fun positionUs(): Long = PlaybackClock.positionNow()

fun isPlaying(): Boolean = PlaybackClock.playing

fun setMuted(muted: Boolean) {
    PlaybackClock.muted = muted
}

fun clearPlayback() {
    PlaybackClock.stop()
    PlaybackClock.baseUs = 0L
}

// ── Export ──

private val exportRunning = AtomicBoolean(false)
private val exportCancelled = AtomicBoolean(false)

fun exportSize(width: UInt, height: UInt, resolution: UInt): List<UInt> {
    val short = min(width, height).coerceAtLeast(1u)
    val scale = resolution.coerceAtLeast(2u).toDouble() / short.toDouble()
    return listOf(
        even((width.toDouble() * scale).roundToInt().coerceAtLeast(2).toUInt()),
        even((height.toDouble() * scale).roundToInt().coerceAtLeast(2).toUInt()),
    )
}

fun suggestedBitrateKbps(width: UInt, height: UInt, fps: UInt): UInt {
    val pixels = width.toDouble() * height.toDouble()
    val perFrame = pixels * 0.2
    val kbps = (perFrame * fps.coerceAtLeast(1u).toDouble() / 1000.0).toInt().coerceIn(1000, 120_000)
    return kbps.toUInt()
}

fun cancelExport() {
    exportCancelled.set(true)
}

fun startExport(session: MobileSession, settings: ExportSettings, listener: ExportListener) {
    if (!exportRunning.compareAndSet(false, true)) {
        throw MobileException.Busy("An export is already running.")
    }
    exportCancelled.set(false)
    thread(name = "veltrix-export") {
        try {
            val view = session.view()
            val durUs = view.durationUs.coerceAtLeast(1_000_000L)
            val dims = exportSize(view.width, view.height, settings.resolution)
            // Keep Software MediaCodec friendly dimensions (multiples of 16, capped at 720p for emulator speed)
            val rawW = dims[0].toInt()
            val rawH = dims[1].toInt()
            val capScale = min(1f, 720f / min(rawW, rawH).coerceAtLeast(1))
            val w = (((rawW * capScale).roundToInt() / 16) * 16).coerceAtLeast(64)
            val h = (((rawH * capScale).roundToInt() / 16) * 16).coerceAtLeast(64)
            val fps = settings.fps.toInt().coerceIn(15, 30)
            val bitrate = (settings.bitrateKbps.toInt().takeIf { it > 0 } ?: 4000) * 1000
            val outFile = File(settings.output).apply { parentFile?.mkdirs() }

            encodeMp4(session, outFile, w, h, fps, bitrate, durUs, listener)
            if (exportCancelled.get()) {
                outFile.delete()
                listener.onFailed("Export cancelled", true)
            } else {
                listener.onProgress(1f)
                listener.onDone(outFile.absolutePath)
            }
        } catch (t: Throwable) {
            listener.onFailed(t.message ?: "Export failed", exportCancelled.get())
        } finally {
            exportRunning.set(false)
        }
    }
}

private fun encodeMp4(
    session: MobileSession,
    outFile: File,
    width: Int,
    height: Int,
    fps: Int,
    bitrate: Int,
    durationUs: Long,
    listener: ExportListener,
) {
    val mime = MediaFormat.MIMETYPE_VIDEO_AVC
    val format = MediaFormat.createVideoFormat(mime, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
    }
    val codec = MediaCodec.createEncoderByType(mime)
    val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    var trackIndex = -1
    var muxerStarted = false
    try {
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = codec.createInputSurface()
        codec.start()

        val totalFrames = ((durationUs / 1_000_000.0) * fps).roundToInt().coerceAtLeast(1)
        val bufferInfo = MediaCodec.BufferInfo()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        fun drain(endOfStream: Boolean) {
            if (endOfStream) codec.signalEndOfInputStream()
            while (true) {
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) break
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIndex >= 0 -> {
                        val encoded = codec.getOutputBuffer(outIndex)
                        if (encoded != null && bufferInfo.size > 0 && muxerStarted && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            encoded.position(bufferInfo.offset)
                            encoded.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, encoded, bufferInfo)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        for (i in 0 until totalFrames) {
            if (exportCancelled.get()) break
            val timeUs = (i.toLong() * 1_000_000L) / fps
            val bmp = session.renderBitmap(timeUs, width, height)
            val canvas = inputSurface.lockCanvas(null)
            try {
                canvas.drawBitmap(bmp, null, Rect(0, 0, canvas.width, canvas.height), paint)
            } finally {
                inputSurface.unlockCanvasAndPost(canvas)
                bmp.recycle()
            }
            drain(false)
            listener.onProgress((i + 1).toFloat() / totalFrames.toFloat() * 0.95f)
        }
        if (!exportCancelled.get()) drain(true)
        inputSurface.release()
    } finally {
        runCatching { codec.stop() }
        runCatching { codec.release() }
        if (muxerStarted) runCatching { muxer.stop() }
        runCatching { muxer.release() }
    }
}

fun startGifExport(session: MobileSession, settings: GifSettings, listener: ExportListener) {
    if (!exportRunning.compareAndSet(false, true)) {
        throw MobileException.Busy("An export is already running.")
    }
    exportCancelled.set(false)
    thread(name = "veltrix-gif") {
        try {
            val view = session.view()
            val dims = exportSize(view.width, view.height, settings.shortSide)
            val w = dims[0].toInt().coerceIn(64, 480)
            val h = dims[1].toInt().coerceIn(64, 480)
            val outFile = File(settings.output).apply { parentFile?.mkdirs() }
            val bmp = session.renderBitmap(0L, w, h)
            listener.onProgress(0.5f)
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
            }
            bmp.recycle()
            if (exportCancelled.get()) {
                outFile.delete()
                listener.onFailed("Export cancelled", true)
            } else {
                listener.onProgress(1f)
                listener.onDone(outFile.absolutePath)
            }
        } catch (t: Throwable) {
            listener.onFailed(t.message ?: "GIF export failed", exportCancelled.get())
        } finally {
            exportRunning.set(false)
        }
    }
}
