package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

class MobileSession private constructor(
    private val projectDir: File,
    private var doc: JSONObject,
) : AutoCloseable {

    private val lock = Any()
    private val idCounter = AtomicInteger(100)
    private var revision: Long = 1L
    private val undoStack = ArrayDeque<Pair<String, String>>() // (label, docJson)
    private val redoStack = ArrayDeque<Pair<String, String>>()
    private var activeGesture: String? = null

    companion object {
        private const val STILL_SEC = 5.0
        private const val STICKER_PREFIX = "sticker-"
        private const val BG_KEY = "capcraftBackground"
        private const val CLIP_BG_KEY = "capcraftClipBackgrounds"
        private const val ALL_VIDEOS_KEY = "capcraftAllVideos"
        private const val CAPTIONS_KEY = "capcraftCaptions"

        fun open(path: String): MobileSession {
            val dir = File(path).apply { mkdirs() }
            val loaded = runCatching { readDocument(dir) }
                .getOrElse { defaultDocument(dir.name, 1080u, 1920u, 30u) }
            val session = MobileSession(dir, loaded)
            session.seedCounter()
            return session
        }
    }

    override fun close() {
        runCatching { save() }
    }

    private fun seedCounter() {
        var maxId = 100
        fun scan(id: String) {
            val num = id.dropWhile { !it.isDigit() }.toIntOrNull() ?: return
            if (num >= maxId) maxId = num + 1
        }
        val media = doc.optJSONArray("media")
        if (media != null) for (i in 0 until media.length()) scan(media.optJSONObject(i)?.optString("id").orEmpty())
        val tl = activeTimeline()
        val tracks = tl.optJSONArray("tracks")
        if (tracks != null) for (i in 0 until tracks.length()) scan(tracks.optJSONObject(i)?.optString("id").orEmpty())
        val clips = tl.optJSONArray("clips")
        if (clips != null) for (i in 0 until clips.length()) scan(clips.optJSONObject(i)?.optString("id").orEmpty())
        idCounter.set(maxId)
    }

    private fun nextId(prefix: String): String = "$prefix${idCounter.incrementAndGet()}"

    private fun activeTimeline(): JSONObject {
        val timelines = doc.optJSONArray("timelines") ?: JSONArray().also { doc.put("timelines", it) }
        val activeId = doc.optString("activeTimelineId", "")
        for (i in 0 until timelines.length()) {
            val tl = timelines.optJSONObject(i) ?: continue
            if (tl.optString("id") == activeId) return tl
        }
        if (timelines.length() > 0) return timelines.getJSONObject(0)
        val fresh = defaultDocument(doc.optString("name", ""), 1080u, 1920u, 30u).getJSONArray("timelines").getJSONObject(0)
        timelines.put(fresh)
        return fresh
    }

    private fun pushUndo(label: String, gesture: String? = null) {
        if (gesture != null && gesture == activeGesture) return
        activeGesture = gesture
        undoStack.addLast(label to doc.toString())
        if (undoStack.size > 50) undoStack.removeFirst()
        redoStack.clear()
    }

    private fun changed(createdId: String = ""): TimelineView {
        revision++
        return buildView(createdId)
    }

    fun path(): String = projectDir.absolutePath

    fun view(): TimelineView = synchronized(lock) { buildView("") }

    fun endGesture() = synchronized(lock) { activeGesture = null }

    fun undo(): TimelineView = synchronized(lock) {
        if (undoStack.isEmpty()) return buildView("")
        val (label, snapshot) = undoStack.removeLast()
        redoStack.addLast(label to doc.toString())
        doc = JSONObject(snapshot)
        activeGesture = null
        changed()
    }

    fun redo(): TimelineView = synchronized(lock) {
        if (redoStack.isEmpty()) return buildView("")
        val (label, snapshot) = redoStack.removeLast()
        undoStack.addLast(label to doc.toString())
        doc = JSONObject(snapshot)
        activeGesture = null
        changed()
    }

    fun undoName(): String = synchronized(lock) { undoStack.lastOrNull()?.first ?: "" }
    fun redoName(): String = synchronized(lock) { redoStack.lastOrNull()?.first ?: "" }

    fun save() = synchronized(lock) {
        writeDocument(projectDir, doc)
    }

    fun rename(name: String) = synchronized(lock) {
        doc.put("name", name.trim())
        writeDocument(projectDir, doc)
    }

    fun extra(key: String): String = synchronized(lock) {
        val extra = activeTimeline().optJSONObject("extra") ?: return ""
        val v = extra.opt(key)
        if (v == null || v == JSONObject.NULL) "" else v.toString()
    }

    fun document(): String = synchronized(lock) { doc.toString() }

    fun import(path: String): MediaInfo = synchronized(lock) {
        val mediaArr = doc.optJSONArray("media") ?: JSONArray().also { doc.put("media", it) }
        for (i in 0 until mediaArr.length()) {
            val m = mediaArr.optJSONObject(i) ?: continue
            if (m.optString("path") == path) return mediaInfoOf(m)
        }
        val probe = probeMediaFile(path)
        val obj = JSONObject()
            .put("id", nextId("m"))
            .put("kind", probe.kind)
            .put("path", path)
            .put("name", File(path).nameWithoutExtension.ifEmpty { "Clip" })
            .put("duration", seconds(probe.durationUs))
            .put("width", probe.width)
            .put("height", probe.height)
            .put("hasAudio", probe.hasAudio)
        mediaArr.put(obj)
        mediaInfoOf(obj)
    }

    fun importSound(path: String): MediaInfo = synchronized(lock) {
        val probe = probeMediaFile(path)
        if (!probe.hasAudio && probe.kind != "audio") throw MobileException.Failed("That file has no sound.")
        val mediaArr = doc.optJSONArray("media") ?: JSONArray().also { doc.put("media", it) }
        val obj = JSONObject()
            .put("id", nextId("m"))
            .put("kind", "audio")
            .put("path", path)
            .put("name", File(path).nameWithoutExtension.ifEmpty { "Audio" })
            .put("duration", seconds(probe.durationUs.coerceAtLeast(1_000_000L)))
            .put("width", 0)
            .put("height", 0)
            .put("hasAudio", true)
        mediaArr.put(obj)
        mediaInfoOf(obj)
    }

    private fun mediaInfoOf(m: JSONObject) = MediaInfo(
        id = m.optString("id"),
        kind = m.optString("kind", "video"),
        durationUs = micros(m.optDouble("duration", 0.0)),
        width = m.optInt("width", 0).coerceAtLeast(0).toUInt(),
        height = m.optInt("height", 0).coerceAtLeast(0).toUInt(),
        hasAudio = m.optBoolean("hasAudio", false),
    )

    private fun findMedia(id: String): JSONObject? {
        val arr = doc.optJSONArray("media") ?: return null
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            if (m.optString("id") == id) return m
        }
        return null
    }

    private fun findClip(id: String): JSONObject? {
        val arr = activeTimeline().optJSONArray("clips") ?: return null
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            if (c.optString("id") == id) return c
        }
        return null
    }

    private fun mainTrackId(): String {
        val tracks = activeTimeline().optJSONArray("tracks") ?: JSONArray().also { activeTimeline().put("tracks", it) }
        if (tracks.length() == 0) {
            tracks.put(JSONObject().put("id", "t1").put("name", "Main").put("muted", false).put("visible", true))
        }
        return tracks.getJSONObject(0).optString("id", "t1")
    }

    private fun makeClip(
        trackId: String,
        kind: String,
        mediaId: String,
        name: String,
        start: Double,
        duration: Double,
    ): JSONObject = JSONObject()
        .put("id", nextId("c"))
        .put("trackId", trackId)
        .put("kind", kind)
        .put("mediaId", mediaId)
        .put("name", name)
        .put("start", start.coerceAtLeast(0.0))
        .put("duration", duration.coerceAtLeast(0.1))
        .put("sourceStart", 0.0)
        .put("speed", 1.0)
        .put("volume", 1.0)
        .put("fadeIn", 0.0)
        .put("fadeOut", 0.0)
        .put("opacity", 1.0)
        .put("scale", 1.0)
        .put("offsetX", 0.0)
        .put("offsetY", 0.0)
        .put("rotation", 0.0)
        .put("stretchX", 1.0)
        .put("stretchY", 1.0)
        .put("muted", false)
        .put("flipH", false)
        .put("flipV", false)
        .put("videoEffects", JSONArray())
        .put("filters", JSONArray())
        .put("keys", JSONArray())

    private fun ensureTrackFor(kind: RowKind, start: Double, duration: Double): String {
        val tl = activeTimeline()
        val tracks = tl.optJSONArray("tracks") ?: JSONArray().also { tl.put("tracks", it) }
        val clips = tl.optJSONArray("clips") ?: JSONArray().also { tl.put("clips", it) }
        val mainId = mainTrackId()
        if (kind == RowKind.MAIN) return mainId

        for (ti in 1 until tracks.length()) {
            val t = tracks.getJSONObject(ti)
            val tid = t.optString("id")
            val role = trackRole(tl, ti)
            if (role == kind) {
                var overlaps = false
                for (ci in 0 until clips.length()) {
                    val c = clips.getJSONObject(ci)
                    if (c.optString("trackId") != tid) continue
                    val cs = c.optDouble("start", 0.0)
                    val ce = cs + c.optDouble("duration", 0.0)
                    if (start < ce - 1e-4 && start + duration > cs + 1e-4) {
                        overlaps = true
                        break
                    }
                }
                if (!overlaps) return tid
            }
        }
        val newId = nextId("t")
        tracks.put(JSONObject().put("id", newId).put("name", kind.name).put("muted", false).put("visible", true))
        return newId
    }

    private fun packMainTrack() {
        val tl = activeTimeline()
        val mainId = mainTrackId()
        val clips = tl.optJSONArray("clips") ?: return
        val mainClips = mutableListOf<JSONObject>()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") == mainId) mainClips += c
        }
        mainClips.sortBy { it.optDouble("start", 0.0) }
        var at = 0.0
        for (c in mainClips) {
            c.put("start", at)
            at += c.optDouble("duration", 0.1).coerceAtLeast(0.1)
        }
    }

    fun addToMain(mediaIds: List<String>, atUs: Long): TimelineView = synchronized(lock) {
        if (mediaIds.isEmpty()) return buildView("")
        pushUndo("Add clips")
        val tl = activeTimeline()
        val mainId = mainTrackId()
        val clips = tl.optJSONArray("clips") ?: JSONArray().also { tl.put("clips", it) }
        var wasEmpty = true
        var endSec = 0.0
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") == mainId) {
                wasEmpty = false
                endSec = max(endSec, c.optDouble("start", 0.0) + c.optDouble("duration", 0.0))
            }
        }
        if (wasEmpty) {
            val first = findMedia(mediaIds.first())
            val w = first?.optInt("width", 0) ?: 0
            val h = first?.optInt("height", 0) ?: 0
            if (w > 0 && h > 0) {
                val short = min(w, h).coerceAtLeast(1)
                val scale = if (short > 1080) 1080.0 / short else 1.0
                val video = tl.optJSONObject("video") ?: JSONObject().also { tl.put("video", it) }
                video.put("width", even((w * scale).roundToInt().toUInt()).toInt())
                video.put("height", even((h * scale).roundToInt().toUInt()).toInt())
            }
        }
        var cursor = if (wasEmpty) 0.0 else endSec
        var lastId = ""
        for (mid in mediaIds) {
            val m = findMedia(mid) ?: continue
            val kind = m.optString("kind", "video")
            val dur = m.optDouble("duration", 0.0).let { if (it > 0.05) it else STILL_SEC }
            val clip = makeClip(mainId, kind, mid, m.optString("name", "Clip"), cursor, dur)
            clips.put(clip)
            lastId = clip.optString("id")
            cursor += dur
        }
        packMainTrack()
        changed(lastId)
    }

    fun addOverlay(mediaId: String, atUs: Long): TimelineView = synchronized(lock) {
        val m = findMedia(mediaId) ?: throw MobileException.Failed("Media not found.")
        pushUndo("Add overlay")
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = m.optDouble("duration", 0.0).let { if (it > 0.05) it else STILL_SEC }
        val trackId = ensureTrackFor(RowKind.OVERLAY, start, dur)
        val clip = makeClip(trackId, m.optString("kind", "video"), mediaId, m.optString("name", "Overlay"), start, dur)
        activeTimeline().getJSONArray("clips").put(clip)
        changed(clip.optString("id"))
    }

    fun addAudio(mediaId: String, atUs: Long): TimelineView = synchronized(lock) {
        val m = findMedia(mediaId) ?: throw MobileException.Failed("Audio not found.")
        pushUndo("Add audio")
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = m.optDouble("duration", 0.0).let { if (it > 0.05) it else STILL_SEC }
        val trackId = ensureTrackFor(RowKind.AUDIO, start, dur)
        val clip = makeClip(trackId, "audio", mediaId, m.optString("name", "Audio"), start, dur)
        activeTimeline().getJSONArray("clips").put(clip)
        changed(clip.optString("id"))
    }

    fun addSticker(mediaId: String, atUs: Long, durationUs: Long): TimelineView = synchronized(lock) {
        val m = findMedia(mediaId) ?: throw MobileException.Failed("Sticker not found.")
        pushUndo("Add sticker")
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val trackId = ensureTrackFor(RowKind.TEXT, start, dur)
        val rawName = m.optString("name", "sticker")
        val stickerName = if (rawName.startsWith(STICKER_PREFIX)) rawName else "$STICKER_PREFIX$rawName"
        val clip = makeClip(trackId, "image", mediaId, stickerName, start, dur).put("scale", 0.35)
        activeTimeline().getJSONArray("clips").put(clip)
        changed(clip.optString("id"))
    }

    fun addText(atUs: Long, durationUs: Long, style: String): TimelineView = synchronized(lock) {
        pushUndo("Add text")
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val styleObj = if (style.isBlank()) JSONObject().put("text", "Text") else runCatching { JSONObject(style) }.getOrDefault(JSONObject().put("text", "Text"))
        if (!styleObj.has("text")) styleObj.put("text", "Text")
        val trackId = ensureTrackFor(RowKind.TEXT, start, dur)
        val clip = makeClip(trackId, "text", "", styleObj.optString("text", "Text"), start, dur)
            .put("text", styleObj)
        activeTimeline().getJSONArray("clips").put(clip)
        changed(clip.optString("id"))
    }

    fun addShape(atUs: Long, durationUs: Long, style: String, name: String): TimelineView = synchronized(lock) {
        pushUndo("Add shape")
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val styleObj = runCatching { JSONObject(style) }.getOrDefault(JSONObject().put("kind", "rectangle").put("fill", "#FFFFFF"))
        val trackId = ensureTrackFor(RowKind.TEXT, start, dur)
        val clip = makeClip(trackId, "shape", "", name.ifEmpty { "Shape" }, start, dur)
            .put("shape", styleObj)
            .put("scale", 0.35)
        activeTimeline().getJSONArray("clips").put(clip)
        changed(clip.optString("id"))
    }

    fun addLayer(effectId: String, name: String, atUs: Long, durationUs: Long): TimelineView = synchronized(lock) {
        pushUndo("Add layer")
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val isFilter = BuiltInPackages.all.firstOrNull { it.id == effectId }?.kind == "filter"
        val trackId = ensureTrackFor(if (isFilter) RowKind.FILTER else RowKind.EFFECT, start, dur)
        val fx = JSONArray().put(JSONObject().put("id", effectId).put("params", JSONObject()))
        val clip = makeClip(trackId, "layer", "", name.ifEmpty { effectId }, start, dur)
            .put("videoEffects", fx)
        activeTimeline().getJSONArray("clips").put(clip)
        changed(clip.optString("id"))
    }

    fun delete(clipIds: List<String>): TimelineView = synchronized(lock) {
        if (clipIds.isEmpty()) return buildView("")
        pushUndo("Delete")
        val set = clipIds.toSet()
        val tl = activeTimeline()
        val old = tl.getJSONArray("clips")
        val next = JSONArray()
        for (i in 0 until old.length()) {
            val c = old.getJSONObject(i)
            if (c.optString("id") !in set) next.put(c)
        }
        tl.put("clips", next)
        packMainTrack()
        changed()
    }

    fun split(clipIds: List<String>, atUs: Long): TimelineView = synchronized(lock) {
        val at = seconds(atUs)
        pushUndo("Split")
        val tl = activeTimeline()
        val clips = tl.getJSONArray("clips")
        var created = ""
        for (cid in clipIds) {
            val orig = findClip(cid) ?: continue
            val start = orig.optDouble("start", 0.0)
            val dur = orig.optDouble("duration", 0.0)
            if (at <= start + 0.05 || at >= start + dur - 0.05) continue
            val leftDur = at - start
            val rightDur = dur - leftDur
            val speed = orig.optDouble("speed", 1.0).coerceAtLeast(0.05)
            val right = JSONObject(orig.toString())
            right.put("id", nextId("c"))
            right.put("start", at)
            right.put("duration", rightDur)
            right.put("sourceStart", orig.optDouble("sourceStart", 0.0) + leftDur * speed)
            orig.put("duration", leftDur)
            clips.put(right)
            created = right.optString("id")
        }
        packMainTrack()
        changed(created)
    }

    fun cutRange(startUs: Long, endUs: Long): TimelineView = synchronized(lock) {
        if (endUs <= startUs) return buildView("")
        pushUndo("Cut range")
        val start = seconds(startUs)
        val end = seconds(endUs)
        val mainId = mainTrackId()
        val clips = activeTimeline().getJSONArray("clips")
        val toRemove = mutableListOf<String>()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") != mainId) continue
            val cs = c.optDouble("start", 0.0)
            val ce = cs + c.optDouble("duration", 0.0)
            if (cs >= start - 0.01 && ce <= end + 0.01) toRemove += c.optString("id")
        }
        if (toRemove.isNotEmpty()) return delete(toRemove)
        changed()
    }

    fun trim(clipId: String, head: Boolean, deltaUs: Long): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: return buildView("")
        pushUndo("Trim")
        val delta = seconds(deltaUs)
        val start = clip.optDouble("start", 0.0)
        val dur = clip.optDouble("duration", 0.1)
        if (head) {
            val clamped = delta.coerceIn(-start, dur - 0.1)
            clip.put("start", (start + clamped).coerceAtLeast(0.0))
            clip.put("duration", (dur - clamped).coerceAtLeast(0.1))
            clip.put("sourceStart", (clip.optDouble("sourceStart", 0.0) + clamped * clip.optDouble("speed", 1.0)).coerceAtLeast(0.0))
        } else {
            clip.put("duration", (dur + delta).coerceAtLeast(0.1))
        }
        if (clip.optString("trackId") == mainTrackId()) packMainTrack()
        changed()
    }

    fun moveClip(clipId: String, trackId: String, startUs: Long): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: return buildView("")
        pushUndo("Move")
        if (trackId.isNotEmpty()) clip.put("trackId", trackId)
        clip.put("start", seconds(startUs).coerceAtLeast(0.0))
        changed()
    }

    fun reorderMain(clipId: String, index: UInt): TimelineView = synchronized(lock) {
        pushUndo("Reorder")
        val mainId = mainTrackId()
        val clips = activeTimeline().getJSONArray("clips")
        val mainClips = mutableListOf<JSONObject>()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") == mainId) mainClips += c
        }
        mainClips.sortBy { it.optDouble("start", 0.0) }
        val from = mainClips.indexOfFirst { it.optString("id") == clipId }
        if (from >= 0) {
            val moving = mainClips.removeAt(from)
            mainClips.add(index.toInt().coerceIn(0, mainClips.size), moving)
            var at = 0.0
            for (c in mainClips) {
                c.put("start", at)
                at += c.optDouble("duration", 0.1)
            }
        }
        changed()
    }

    fun duplicate(clipId: String): TimelineView = synchronized(lock) {
        val orig = findClip(clipId) ?: throw MobileException.Failed("Clip not found.")
        pushUndo("Duplicate")
        val copy = JSONObject(orig.toString())
        val newId = nextId("c")
        copy.put("id", newId)
        val end = orig.optDouble("start", 0.0) + orig.optDouble("duration", 0.1)
        copy.put("start", end)
        activeTimeline().getJSONArray("clips").put(copy)
        if (orig.optString("trackId") == mainTrackId()) packMainTrack()
        changed(newId)
    }

    fun setCanvas(width: UInt, height: UInt): TimelineView = synchronized(lock) {
        pushUndo("Ratio")
        val video = activeTimeline().optJSONObject("video") ?: JSONObject().also { activeTimeline().put("video", it) }
        video.put("width", even(width).toInt())
        video.put("height", even(height).toInt())
        changed()
    }

    fun setFps(fps: UInt): TimelineView = synchronized(lock) {
        pushUndo("Frame rate")
        val video = activeTimeline().optJSONObject("video") ?: JSONObject().also { activeTimeline().put("video", it) }
        video.put("rateNum", fps.coerceAtLeast(1u).toLong())
        video.put("rateDen", 1L)
        changed()
    }

    fun apply(command: String, gesture: String?): TimelineView = synchronized(lock) {
        val cmd = runCatching { JSONObject(command) }
            .getOrElse { throw MobileException.Failed("Invalid command JSON") }
        pushUndo(cmd.optString("op", "Edit"), gesture)
        executeCommand(cmd)
        changed()
    }

    fun applyBatch(commands: String): TimelineView = synchronized(lock) {
        val arr = runCatching { JSONArray(commands) }
            .getOrElse { throw MobileException.Failed("Invalid command batch") }
        pushUndo("Edit")
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { executeCommand(it) }
        }
        changed()
    }

    private fun executeCommand(cmd: JSONObject) {
        when (cmd.optString("op")) {
            "batch" -> {
                val arr = cmd.optJSONArray("commands") ?: return
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { executeCommand(it) }
            }
            "updateClip" -> {
                val clip = findClip(cmd.optString("clipId")) ?: return
                val patch = cmd.optJSONObject("patch") ?: return
                val keys = patch.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = patch.opt(k)
                    if (v == null || v == JSONObject.NULL) clip.remove(k) else clip.put(k, v)
                }
            }
            "setClipTransform" -> {
                val clip = findClip(cmd.optString("clipId")) ?: return
                for (k in listOf("scale", "offsetX", "offsetY", "rotation", "stretchX", "stretchY")) {
                    if (cmd.has(k) && !cmd.isNull(k)) clip.put(k, cmd.optDouble(k))
                }
            }
            "setClipSpeed" -> {
                val clip = findClip(cmd.optString("clipId")) ?: return
                val oldSpeed = clip.optDouble("speed", 1.0).coerceAtLeast(0.05)
                val newSpeed = cmd.optDouble("speed", 1.0).coerceIn(0.1, 100.0)
                val sourceLen = clip.optDouble("duration", 1.0) * oldSpeed
                clip.put("speed", newSpeed)
                clip.remove("speedCurve")
                clip.put("duration", (sourceLen / newSpeed).coerceAtLeast(0.1))
                if (clip.optString("trackId") == mainTrackId()) packMainTrack()
            }
            "setClipSpeedCurve" -> {
                val clip = findClip(cmd.optString("clipId")) ?: return
                val curve = cmd.optJSONArray("curve")
                if (curve == null || curve.length() == 0) clip.remove("speedCurve")
                else clip.put("speedCurve", curve)
            }
            "setClipKey" -> {
                val clip = findClip(cmd.optString("clipId")) ?: return
                val prop = cmd.optString("property")
                val at = cmd.optDouble("at", 0.0)
                val value = cmd.optDouble("value", 0.0)
                val keys = clip.optJSONArray("keys") ?: JSONArray().also { clip.put("keys", it) }
                val next = JSONArray()
                for (i in 0 until keys.length()) {
                    val k = keys.getJSONObject(i)
                    if (!(k.optString("property") == prop && abs(k.optDouble("at", -1.0) - at) < 0.01)) {
                        next.put(k)
                    }
                }
                val entry = JSONObject().put("property", prop).put("at", at).put("value", value)
                if (cmd.has("ease")) entry.put("ease", cmd.opt("ease"))
                next.put(entry)
                clip.put("keys", next)
            }
            "clearClipKeys" -> {
                val clip = findClip(cmd.optString("clipId")) ?: return
                val prop = cmd.optString("property", "")
                val keys = clip.optJSONArray("keys") ?: return
                val next = JSONArray()
                for (i in 0 until keys.length()) {
                    val k = keys.getJSONObject(i)
                    if (prop.isNotEmpty() && k.optString("property") != prop) next.put(k)
                }
                clip.put("keys", next)
            }
            "setTimelineExtra" -> {
                val extra = activeTimeline().optJSONObject("extra") ?: JSONObject().also { activeTimeline().put("extra", it) }
                val k = cmd.optString("key")
                val v = cmd.opt("value")
                if (v == null || v == JSONObject.NULL) extra.remove(k) else extra.put(k, v)
            }
            "setTrackFlag" -> {
                val tid = cmd.optString("trackId")
                val flag = cmd.optString("flag")
                val value = cmd.optBoolean("value", false)
                val tracks = activeTimeline().optJSONArray("tracks") ?: return
                for (i in 0 until tracks.length()) {
                    val t = tracks.getJSONObject(i)
                    if (t.optString("id") == tid) t.put(flag, value)
                }
            }
            "reattachAudio" -> {
                val clip = findClip(cmd.optString("clipId")) ?: return
                clip.put("muted", false)
            }
            "addCutoutStroke" -> {
                val clip = findClip(cmd.optString("clipId")) ?: return
                val strokes = clip.optJSONArray("cutoutStrokes") ?: JSONArray().also { clip.put("cutoutStrokes", it) }
                cmd.opt("stroke")?.let { strokes.put(it) }
            }
        }
    }

    fun toggleKeyframe(clipId: String, timeUs: Long): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: throw MobileException.Failed("Clip not found.")
        pushUndo("Keyframe")
        val start = clip.optDouble("start", 0.0)
        val dur = clip.optDouble("duration", 1.0).coerceAtLeast(0.01)
        val at = ((seconds(timeUs) - start) / dur).coerceIn(0.0, 1.0)
        val keys = clip.optJSONArray("keys") ?: JSONArray().also { clip.put("keys", it) }
        val near = 1.0 / 30.0 / dur
        var hadHere = false
        val remaining = JSONArray()
        for (i in 0 until keys.length()) {
            val k = keys.getJSONObject(i)
            if (abs(k.optDouble("at", -1.0) - at) <= near) hadHere = true else remaining.put(k)
        }
        if (hadHere) {
            clip.put("keys", remaining)
        } else {
            val props = listOf(
                "scale" to clip.optDouble("scale", 1.0),
                "offsetX" to clip.optDouble("offsetX", 0.0),
                "offsetY" to clip.optDouble("offsetY", 0.0),
                "rotation" to clip.optDouble("rotation", 0.0),
                "opacity" to clip.optDouble("opacity", 1.0),
            )
            for ((p, v) in props) {
                remaining.put(JSONObject().put("property", p).put("at", at).put("value", v))
            }
            clip.put("keys", remaining)
        }
        changed()
    }

    fun renderBitmap(timeUs: Long, width: Int, height: Int, previewEffectId: String? = null): Bitmap =
        synchronized(lock) {
            FrameRenderer.render(doc, activeTimeline(), timeUs, width, height, previewEffectId)
        }

    fun frame(timeUs: Long, width: UInt, height: UInt, motion: Motion): Picture {
        val bmp = renderBitmap(timeUs, even(width).toInt(), even(height).toInt())
        val pic = bitmapToPicture(bmp)
        bmp.recycle()
        return pic
    }

    fun frameWith(timeUs: Long, effectId: String, width: UInt, height: UInt): Picture {
        val bmp = renderBitmap(timeUs, even(width).toInt(), even(height).toInt(), previewEffectId = effectId)
        val pic = bitmapToPicture(bmp)
        bmp.recycle()
        return pic
    }

    fun clipBoxes(timeUs: Long): List<ClipBox> = synchronized(lock) {
        val tl = activeTimeline()
        val video = tl.optJSONObject("video")
        val fw = (video?.optInt("width", 1080) ?: 1080).toDouble().coerceAtLeast(2.0)
        val fh = (video?.optInt("height", 1920) ?: 1920).toDouble().coerceAtLeast(2.0)
        val time = seconds(timeUs)
        val tracks = tl.optJSONArray("tracks") ?: JSONArray()
        val clips = tl.optJSONArray("clips") ?: JSONArray()
        val boxes = mutableListOf<Pair<Int, ClipBox>>()

        for (ci in 0 until clips.length()) {
            val clip = clips.getJSONObject(ci)
            val start = clip.optDouble("start", 0.0)
            val dur = clip.optDouble("duration", 0.0)
            if (time < start || time >= start + dur) continue
            val kind = clip.optString("kind")
            if (kind !in setOf("video", "image", "text", "shape")) continue
            val tid = clip.optString("trackId")
            var trackIndex = 0
            for (ti in 0 until tracks.length()) {
                if (tracks.getJSONObject(ti).optString("id") == tid) {
                    trackIndex = ti
                    break
                }
            }
            val scale = clip.optDouble("scale", 1.0)
            val offsetX = clip.optDouble("offsetX", 0.0)
            val offsetY = clip.optDouble("offsetY", 0.0)
            val rotation = clip.optDouble("rotation", 0.0)
            val (bw, bh) = when (kind) {
                "text" -> (0.5 * scale) to (0.12 * scale)
                "shape" -> (0.35 * scale) to (0.35 * scale * (fw / fh))
                else -> {
                    val m = findMedia(clip.optString("mediaId"))
                    val mw = (m?.optInt("width", fw.toInt()) ?: fw.toInt()).toDouble().coerceAtLeast(1.0)
                    val mh = (m?.optInt("height", fh.toInt()) ?: fh.toInt()).toDouble().coerceAtLeast(1.0)
                    val fit = min(fw / mw, fh / mh)
                    ((mw * fit * scale) / fw) to ((mh * fit * scale) / fh)
                }
            }
            boxes += trackIndex to ClipBox(
                clipId = clip.optString("id"),
                cx = 0.5 + offsetX,
                cy = 0.5 + offsetY,
                width = bw.coerceIn(0.05, 4.0),
                height = bh.coerceIn(0.05, 4.0),
                rotation = rotation,
                scale = scale,
                offsetX = offsetX,
                offsetY = offsetY,
            )
        }
        boxes.sortedByDescending { it.first }.map { it.second }
    }

    fun restack(clipId: String, step: Int): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: return buildView("")
        val tracks = activeTimeline().optJSONArray("tracks") ?: return buildView("")
        val tid = clip.optString("trackId")
        val idx = (0 until tracks.length()).firstOrNull { tracks.getJSONObject(it).optString("id") == tid } ?: return buildView("")
        if (idx == 0) return buildView("")
        val dst = (idx + step).coerceIn(1, tracks.length() - 1)
        if (dst == idx) return buildView("")
        pushUndo("Reorder layer")
        val list = (0 until tracks.length()).map { tracks.getJSONObject(it) }.toMutableList()
        val moving = list.removeAt(idx)
        list.add(dst, moving)
        val next = JSONArray()
        list.forEach { next.put(it) }
        activeTimeline().put("tracks", next)
        changed()
    }

    fun setReach(clipId: String, all: Boolean): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: return buildView("")
        pushUndo("Effect scope")
        val extra = activeTimeline().optJSONObject("extra") ?: JSONObject().also { activeTimeline().put("extra", it) }
        val arr = extra.optJSONArray(ALL_VIDEOS_KEY) ?: JSONArray()
        val set = (0 until arr.length()).map { arr.optString(it) }.toMutableSet()
        if (all) set.add(clip.optString("trackId")) else set.remove(clip.optString("trackId"))
        extra.put(ALL_VIDEOS_KEY, JSONArray(set.toList()))
        changed(clipId)
    }

    fun arrange(clipId: String, targetId: String, above: Boolean): TimelineView = synchronized(lock) {
        val c1 = findClip(clipId) ?: return buildView("")
        val c2 = findClip(targetId) ?: return buildView("")
        val tracks = activeTimeline().optJSONArray("tracks") ?: return buildView("")
        val from = (0 until tracks.length()).firstOrNull { tracks.getJSONObject(it).optString("id") == c1.optString("trackId") } ?: return buildView("")
        val target = (0 until tracks.length()).firstOrNull { tracks.getJSONObject(it).optString("id") == c2.optString("trackId") } ?: return buildView("")
        if (from == 0 || from == target) return buildView("")
        pushUndo("Arrange layers")
        val list = (0 until tracks.length()).map { tracks.getJSONObject(it) }.toMutableList()
        val moving = list.removeAt(from)
        val insertAt = (if (above) target else target - 1).coerceIn(1, list.size)
        list.add(insertAt, moving)
        val next = JSONArray()
        list.forEach { next.put(it) }
        activeTimeline().put("tracks", next)
        changed(clipId)
    }

    fun toOverlay(clipId: String): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: return buildView("")
        if (clip.optString("trackId") != mainTrackId()) return buildView("")
        pushUndo("Overlay")
        val tid = ensureTrackFor(RowKind.OVERLAY, clip.optDouble("start", 0.0), clip.optDouble("duration", 1.0))
        clip.put("trackId", tid)
        packMainTrack()
        changed(clipId)
    }

    fun toMain(clipId: String): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: return buildView("")
        if (clip.optString("trackId") == mainTrackId()) return buildView("")
        pushUndo("Main track")
        clip.put("trackId", mainTrackId())
        packMainTrack()
        changed(clipId)
    }

    fun replaceMedia(clipId: String, path: String): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: throw MobileException.Failed("Clip not found.")
        val info = if (clip.optString("kind") == "audio") importSound(path) else import(path)
        pushUndo("Replace")
        clip.put("mediaId", info.id)
        clip.put("sourceStart", 0.0)
        changed()
    }

    fun freeze(clipId: String, atUs: Long): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: throw MobileException.Failed("Clip not found.")
        pushUndo("Freeze")
        val bmp = renderBitmap(atUs, 720, 1280)
        val mediaDir = File(projectDir, "media").apply { mkdirs() }
        val file = File(mediaDir, "freeze-${clipId}-${atUs}.png")
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
        bmp.recycle()
        val info = import(file.absolutePath)
        val at = seconds(atUs)
        val freezeClip = makeClip(clip.optString("trackId"), "image", info.id, "Freeze", at, 3.0)
        activeTimeline().getJSONArray("clips").put(freezeClip)
        if (clip.optString("trackId") == mainTrackId()) packMainTrack()
        changed(freezeClip.optString("id"))
    }

    fun extractAudio(clipId: String): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: throw MobileException.Failed("Clip not found.")
        pushUndo("Extract audio")
        clip.put("muted", true)
        val start = clip.optDouble("start", 0.0)
        val dur = clip.optDouble("duration", 1.0)
        val trackId = ensureTrackFor(RowKind.AUDIO, start, dur)
        val audio = makeClip(trackId, "audio", clip.optString("mediaId"), "Extracted audio", start, dur)
        activeTimeline().getJSONArray("clips").put(audio)
        changed(audio.optString("id"))
    }

    fun reverse(clipId: String): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: throw MobileException.Failed("Clip not found.")
        pushUndo("Reverse")
        clip.put("reversed", !clip.optBoolean("reversed", false))
        changed()
    }

    fun setBackground(json: String): TimelineView = synchronized(lock) {
        pushUndo("Background")
        val extra = activeTimeline().optJSONObject("extra") ?: JSONObject().also { activeTimeline().put("extra", it) }
        if (json.isBlank()) extra.remove(BG_KEY) else extra.put(BG_KEY, JSONObject(json))
        extra.remove(CLIP_BG_KEY)
        changed()
    }

    fun setClipBackground(clipId: String, json: String): TimelineView = synchronized(lock) {
        pushUndo("Background")
        val extra = activeTimeline().optJSONObject("extra") ?: JSONObject().also { activeTimeline().put("extra", it) }
        val map = extra.optJSONObject(CLIP_BG_KEY) ?: JSONObject().also { extra.put(CLIP_BG_KEY, it) }
        if (json.isBlank()) map.remove(clipId) else map.put(clipId, JSONObject(json))
        changed()
    }

    fun clipBackground(clipId: String): String = synchronized(lock) {
        val extra = activeTimeline().optJSONObject("extra") ?: return ""
        val own = extra.optJSONObject(CLIP_BG_KEY)?.optJSONObject(clipId)
        if (own != null) {
            if (own.optString("kind") == "none") "" else own.toString()
        } else {
            extra.optJSONObject(BG_KEY)?.toString() ?: ""
        }
    }

    fun background(): String = synchronized(lock) {
        activeTimeline().optJSONObject("extra")?.optJSONObject(BG_KEY)?.toString() ?: ""
    }

    fun lastingText(clipId: String): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: throw MobileException.Failed("Clip not found.")
        pushUndo("Extend text")
        val dur = seconds(view().durationUs).coerceAtLeast(3.0)
        clip.put("start", 0.0)
        clip.put("duration", dur)
        changed()
    }

    fun autoSplitText(clipId: String): TimelineView = synchronized(lock) {
        val clip = findClip(clipId) ?: throw MobileException.Failed("Clip not found.")
        val style = clip.optJSONObject("text") ?: return buildView("")
        val lines = style.optString("text", "").lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size <= 1) return buildView("")
        pushUndo("Split text")
        val start = clip.optDouble("start", 0.0)
        val total = clip.optDouble("duration", 3.0)
        val part = (total / lines.size).coerceAtLeast(0.2)
        clip.put("duration", part)
        style.put("text", lines.first())
        val clips = activeTimeline().getJSONArray("clips")
        for (i in 1 until lines.size) {
            val next = JSONObject(clip.toString())
            next.put("id", nextId("c"))
            next.put("start", start + part * i)
            next.put("duration", part)
            next.getJSONObject("text").put("text", lines[i])
            clips.put(next)
        }
        changed()
    }

    fun addFont(path: String): List<FontFace> = synchronized(lock) {
        val f = File(path)
        if (!f.isFile) throw MobileException.Failed("Font file not found.")
        val fonts = doc.optJSONArray("fonts") ?: JSONArray().also { doc.put("fonts", it) }
        val family = f.nameWithoutExtension
        fonts.put(JSONObject().put("family", family).put("path", f.absolutePath))
        projectFonts()
    }

    fun projectFonts(): List<FontFace> = synchronized(lock) {
        val fonts = doc.optJSONArray("fonts") ?: return emptyList()
        (0 until fonts.length()).mapNotNull { i ->
            val o = fonts.optJSONObject(i) ?: return@mapNotNull null
            FontFace(o.optString("family"), o.optString("path"))
        }
    }

    fun captionCount(): UInt = synchronized(lock) {
        val extra = activeTimeline().optJSONObject("extra") ?: return 0u
        val ids = extra.optJSONArray(CAPTIONS_KEY) ?: return 0u
        var count = 0
        for (i in 0 until ids.length()) {
            if (findClip(ids.optString(i)) != null) count++
        }
        count.toUInt()
    }

    fun enterCaptions(text: String, atUs: Long): TimelineView = synchronized(lock) {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) throw MobileException.Failed("There are no words to caption.")
        pushUndo("Captions")
        var cursor = seconds(atUs).coerceAtLeast(0.0)
        val totalDur = lines.sumOf { (it.split(Regex("\\s+")).size * 0.5).coerceIn(1.0, 6.0) }
        val trackId = ensureTrackFor(RowKind.TEXT, cursor, totalDur)
        val extra = activeTimeline().optJSONObject("extra") ?: JSONObject().also { activeTimeline().put("extra", it) }
        val ids = extra.optJSONArray(CAPTIONS_KEY) ?: JSONArray().also { extra.put(CAPTIONS_KEY, it) }
        var lastId = ""
        for (line in lines) {
            val dur = (line.split(Regex("\\s+")).size * 0.5).coerceIn(1.0, 6.0)
            val style = JSONObject().put("text", line).put("color", "#FFFFFF").put("background", "#B3000000").put("fontSize", 44.0)
            val clip = makeClip(trackId, "text", "", line, cursor, dur).put("text", style).put("offsetY", 0.32)
            activeTimeline().getJSONArray("clips").put(clip)
            lastId = clip.optString("id")
            ids.put(lastId)
            cursor += dur
        }
        changed(lastId)
    }

    fun importCaptions(text: String): TimelineView {
        val cleaned = text.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.all(Char::isDigit) && !it.contains("-->") && it != "WEBVTT" }
            .joinToString("\n")
        return enterCaptions(cleaned, 0L)
    }

    fun captionsSrt(): String = synchronized(lock) {
        val clips = activeTimeline().optJSONArray("clips") ?: return ""
        val titles = mutableListOf<JSONObject>()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("kind") == "text") titles += c
        }
        if (titles.isEmpty()) throw MobileException.Failed("There are no captions on this timeline.")
        titles.sortBy { it.optDouble("start", 0.0) }
        fun fmt(sec: Double): String {
            val ms = (sec.coerceAtLeast(0.0) * 1000.0).roundToInt()
            val h = ms / 3_600_000
            val m = (ms % 3_600_000) / 60_000
            val s = (ms % 60_000) / 1000
            val r = ms % 1000
            return "%02d:%02d:%02d,%03d".format(h, m, s, r)
        }
        buildString {
            titles.forEachIndexed { idx, c ->
                val st = c.optDouble("start", 0.0)
                val en = st + c.optDouble("duration", 1.0)
                val txt = c.optJSONObject("text")?.optString("text", "") ?: c.optString("name", "")
                append(idx + 1).append('\n')
                append(fmt(st)).append(" --> ").append(fmt(en)).append('\n')
                append(txt).append("\n\n")
            }
        }
    }

    fun enterCaptionsSpoken(text: String, atUs: Long, modelId: String, voice: Int, listener: SpeechListener) {
        runCatching { enterCaptions(text, atUs) }
            .onSuccess { listener.onDone(it) }
            .onFailure { listener.onFailed(it.message ?: "Could not add captions.") }
    }

    fun autoCaptions(modelId: String, replace: Boolean, listener: SpeechListener) {
        listener.onFailed("Auto captions require the native Whisper runtime build.")
    }

    fun autoLyrics(modelId: String, replace: Boolean, listener: SpeechListener) {
        listener.onFailed("Auto lyrics require the native Whisper runtime build.")
    }

    fun transcript(modelId: String, listener: TranscriptListener) {
        listener.onFailed("Transcript recognition requires the native Whisper runtime build.")
    }

    fun textToSpeech(clipId: String, modelId: String, voice: Int, listener: SpeechListener) {
        listener.onFailed("Offline text-to-speech requires the native ONNX voice runtime build.")
    }

    fun speakText(text: String, atUs: Long, modelId: String, voice: Int, listener: SpeechListener) {
        listener.onFailed("Offline text-to-speech requires the native ONNX voice runtime build.")
    }

    fun removePauses(shortestUs: Long, lines: List<TranscriptLine>): PausesRemoved = PausesRemoved(view(), lines)

    fun bodyEffect(clipId: String, kind: String, listener: SpeechListener) {
        val v = synchronized(lock) {
            val clip = findClip(clipId) ?: throw MobileException.Failed("Clip not found.")
            pushUndo("Body effect")
            if (kind.isEmpty()) clip.remove("bodyEffect") else clip.put("bodyEffect", kind)
            changed()
        }
        listener.onDone(v)
    }

    fun removeBackground(clipId: String, on: Boolean, listener: SpeechListener) {
        val v = synchronized(lock) {
            val clip = findClip(clipId) ?: throw MobileException.Failed("Clip not found.")
            pushUndo("Remove background")
            if (on) clip.put("cutout", JSONObject().put("mode", "auto")) else clip.remove("cutout")
            changed()
        }
        listener.onDone(v)
    }

    fun cancelBackground() {}
    fun readSmartStrokes(clipId: String, listener: SpeechListener) { listener.onDone(view()) }
    fun cancelSmartStrokes() {}

    fun enhance(clipId: String, on: Boolean, listener: SpeechListener) {
        listener.onProgress(1f, "work")
        listener.onDone(view())
    }

    fun stabilize(clipId: String, level: UInt, listener: SpeechListener) {
        listener.onProgress(1f, "work")
        listener.onDone(view())
    }

    fun smoothSlowMotion(clipId: String, on: Boolean, listener: SpeechListener) {
        listener.onProgress(1f, "work")
        listener.onDone(view())
    }

    fun removeFlicker(clipId: String, on: Boolean, listener: SpeechListener) {
        listener.onProgress(1f, "work")
        listener.onDone(view())
    }

    fun isolateVoice(clipId: String, on: Boolean, listener: SpeechListener) {
        listener.onProgress(1f, "work")
        listener.onDone(view())
    }

    fun motionBlur(clipId: String, blur: UInt, blend: UInt, direction: UInt, times: UInt, listener: SpeechListener) {
        listener.onProgress(1f, "work")
        listener.onDone(view())
    }

    fun autoReframe(clipId: String, listener: SpeechListener) {
        listener.onProgress(1f, "work")
        listener.onDone(view())
    }

    fun matchLoudness(clipId: String, on: Boolean): TimelineView = view()

    fun track(followerId: String, x: Double, y: Double, listener: TrackListener) {
        listener.onProgress(1f)
        listener.onDone(view())
    }

    fun cameraTrack(clipId: String, x: Double, y: Double, zoom: Double, listener: TrackListener) {
        val v = synchronized(lock) {
            val clip = findClip(clipId) ?: throw MobileException.Failed("Clip not found.")
            pushUndo("Camera tracking")
            val clampedZoom = zoom.coerceIn(1.0, 2.5)
            clip.put("scale", clampedZoom)
            clip.put("offsetX", ((0.5 - x) * (clampedZoom - 1.0)).coerceIn(-0.5, 0.5))
            clip.put("offsetY", ((0.5 - y) * (clampedZoom - 1.0)).coerceIn(-0.5, 0.5))
            changed()
        }
        listener.onProgress(1f)
        listener.onDone(v)
    }

    fun destroy() {
        runCatching { save() }
    }

    private fun trackRole(tl: JSONObject, index: Int): RowKind? {
        if (index == 0) return RowKind.MAIN
        val tid = tl.getJSONArray("tracks").getJSONObject(index).optString("id")
        val clips = tl.optJSONArray("clips") ?: return null
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") != tid) continue
            return when (c.optString("kind")) {
                "image" -> if (c.optString("name").startsWith(STICKER_PREFIX)) RowKind.TEXT else RowKind.OVERLAY
                "video" -> RowKind.OVERLAY
                "audio", "soundLayer" -> RowKind.AUDIO
                "text", "shape" -> RowKind.TEXT
                "layer" -> {
                    val fxId = c.optJSONArray("videoEffects")?.optJSONObject(0)?.optString("id")
                    val isFilter = BuiltInPackages.all.firstOrNull { it.id == fxId }?.kind == "filter"
                    if (isFilter) RowKind.FILTER else RowKind.EFFECT
                }
                else -> RowKind.OVERLAY
            }
        }
        return null
    }

    private fun buildView(createdId: String): TimelineView {
        val tl = activeTimeline()
        val video = tl.optJSONObject("video")
        val tracks = tl.optJSONArray("tracks") ?: JSONArray()
        val clips = tl.optJSONArray("clips") ?: JSONArray()
        val extra = tl.optJSONObject("extra")
        val allVideosSet = mutableSetOf<String>().apply {
            val arr = extra?.optJSONArray(ALL_VIDEOS_KEY)
            if (arr != null) for (i in 0 until arr.length()) add(arr.optString(i))
        }

        var maxEndSec = 0.0
        val rows = mutableListOf<RowView>()
        for (ti in 0 until tracks.length()) {
            val t = tracks.getJSONObject(ti)
            val tid = t.optString("id")
            val role = trackRole(tl, ti) ?: continue
            val rowClips = mutableListOf<ClipView>()
            for (ci in 0 until clips.length()) {
                val c = clips.getJSONObject(ci)
                if (c.optString("trackId") != tid) continue
                val start = c.optDouble("start", 0.0)
                val dur = c.optDouble("duration", 0.0)
                maxEndSec = max(maxEndSec, start + dur)
                val m = findMedia(c.optString("mediaId"))
                val kind = c.optString("kind", "video")
                val fxId = c.optJSONArray("videoEffects")?.optJSONObject(0)?.optString("id") ?: ""
                val trans = c.optJSONObject("transitionIn")
                val transId = trans?.optString("id") ?: ""
                val transUs = micros(trans?.optDouble("duration", 0.0) ?: 0.0)
                val keys = mutableListOf<Long>()
                c.optJSONArray("keys")?.let { ka ->
                    for (ki in 0 until ka.length()) {
                        val at = ka.optJSONObject(ki)?.optDouble("at", 0.0) ?: continue
                        keys += micros(at * dur)
                    }
                }
                rowClips += ClipView(
                    id = c.optString("id"),
                    trackId = tid,
                    kind = kind,
                    mediaId = c.optString("mediaId", ""),
                    name = c.optString("name", ""),
                    path = m?.optString("path", "") ?: "",
                    startUs = micros(start),
                    durationUs = micros(dur),
                    sourceStartUs = micros(c.optDouble("sourceStart", 0.0)),
                    mediaDurationUs = micros(m?.optDouble("duration", 0.0) ?: 0.0),
                    mediaWidth = (m?.optInt("width", 0) ?: 0).coerceAtLeast(0).toUInt(),
                    mediaHeight = (m?.optInt("height", 0) ?: 0).coerceAtLeast(0).toUInt(),
                    speed = c.optDouble("speed", 1.0),
                    curved = (c.optJSONArray("speedCurve")?.length() ?: 0) > 0,
                    volume = c.optDouble("volume", 1.0),
                    fadeInUs = micros(c.optDouble("fadeIn", 0.0)),
                    fadeOutUs = micros(c.optDouble("fadeOut", 0.0)),
                    audible = kind == "audio" || (kind == "video" && (m?.optBoolean("hasAudio", true) ?: true)),
                    muted = c.optBoolean("muted", false),
                    text = c.optJSONObject("text")?.optString("text", "") ?: "",
                    effectId = fxId,
                    transitionId = transId,
                    transitionUs = transUs,
                    keysUs = keys.distinct().sorted(),
                    json = c.toString(),
                )
            }
            rowClips.sortBy { it.startUs }
            rows += RowView(
                trackId = tid,
                kind = role,
                muted = t.optBoolean("muted", false),
                visible = t.optBoolean("visible", true),
                allVideos = tid in allVideosSet,
                clips = rowClips,
            )
        }

        return TimelineView(
            revision = revision.toULong(),
            name = doc.optString("name", ""),
            width = (video?.optInt("width", 1080) ?: 1080).coerceAtLeast(2).toUInt(),
            height = (video?.optInt("height", 1920) ?: 1920).coerceAtLeast(2).toUInt(),
            fpsNum = video?.optLong("rateNum", 30L) ?: 30L,
            fpsDen = video?.optLong("rateDen", 1L) ?: 1L,
            durationUs = micros(maxEndSec),
            canUndo = undoStack.isNotEmpty(),
            canRedo = redoStack.isNotEmpty(),
            rows = rows,
            createdId = createdId,
        )
    }
}
