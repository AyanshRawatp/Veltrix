package io.github.artcraftandroid.capcraft.core

sealed class MobileException(message: String) : Exception(message) {
    class Failed(message: String) : MobileException(message)
    class NotStarted(message: String = "the engine has not been started") : MobileException(message)
    class Busy(message: String) : MobileException(message)
}

data class Picture(
    val width: UInt,
    val height: UInt,
    val rgba: ByteArray,
)

data class ProjectSummary(
    val path: String,
    val name: String,
    val width: UInt,
    val height: UInt,
    val durationUs: Long,
    val modifiedMs: Long,
    val sizeBytes: Long,
    val cover: String?,
)

enum class RowKind {
    MAIN,
    OVERLAY,
    EFFECT,
    FILTER,
    TEXT,
    AUDIO,
}

data class ClipView(
    val id: String,
    val trackId: String,
    val kind: String,
    val mediaId: String,
    val name: String,
    val path: String,
    val startUs: Long,
    val durationUs: Long,
    val sourceStartUs: Long,
    val mediaDurationUs: Long,
    val mediaWidth: UInt,
    val mediaHeight: UInt,
    val speed: Double,
    val curved: Boolean,
    val volume: Double,
    val fadeInUs: Long,
    val fadeOutUs: Long,
    val audible: Boolean,
    val muted: Boolean,
    val text: String,
    val effectId: String,
    val transitionId: String,
    val transitionUs: Long,
    val keysUs: List<Long>,
    val json: String,
)

data class RowView(
    val trackId: String,
    val kind: RowKind,
    val muted: Boolean,
    val visible: Boolean,
    val allVideos: Boolean,
    val clips: List<ClipView>,
)

enum class Motion {
    STILL,
    PLAYING,
    SCRUBBING,
}

data class TimelineView(
    val revision: ULong,
    val name: String,
    val width: UInt,
    val height: UInt,
    val fpsNum: Long,
    val fpsDen: Long,
    val durationUs: Long,
    val canUndo: Boolean,
    val canRedo: Boolean,
    val rows: List<RowView>,
    val createdId: String,
)

data class ClipBox(
    val clipId: String,
    val cx: Double,
    val cy: Double,
    val width: Double,
    val height: Double,
    val rotation: Double,
    val scale: Double,
    val offsetX: Double,
    val offsetY: Double,
)

data class MediaInfo(
    val id: String,
    val kind: String,
    val durationUs: Long,
    val width: UInt,
    val height: UInt,
    val hasAudio: Boolean,
)

data class ParamInfo(
    val key: String,
    val label: String,
    val min: Double,
    val max: Double,
    val default: Double,
    val step: Double,
    val unit: String,
)

data class PackageInfo(
    val id: String,
    val name: String,
    val kind: String,
    val category: String,
    val shelves: List<String>,
    val intensity: String,
    val params: List<ParamInfo>,
)

data class FontFace(
    val family: String,
    val path: String,
)

interface ExportListener {
    fun onProgress(fraction: Float)
    fun onDone(path: String)
    fun onFailed(message: String, cancelled: Boolean)
}

data class ExportSettings(
    val resolution: UInt,
    val fps: UInt,
    val bitrateKbps: UInt,
    val hevc: Boolean,
    val output: String,
)

data class GifSettings(
    val output: String,
    val shortSide: UInt,
    val fps: UInt,
)

interface PlaybackListener {
    fun onError(message: String)
}

interface SpeechListener {
    fun onProgress(fraction: Float, stage: String)
    fun onDone(result: TimelineView?)
    fun onFailed(message: String)
}

data class TranscriptLine(
    val startUs: Long,
    val endUs: Long,
    val text: String,
)

interface TranscriptListener {
    fun onProgress(fraction: Float, stage: String)
    fun onDone(lines: List<TranscriptLine>)
    fun onFailed(message: String)
}

data class SpeechModel(
    val id: String,
    val label: String,
    val family: String,
    val sizeBytes: ULong,
    val downloaded: Boolean,
)

data class Voice(
    val id: Int,
    val name: String,
    val family: String,
)

interface TrackListener {
    fun onProgress(fraction: Float)
    fun onDone(result: TimelineView)
    fun onFailed(message: String)
}

data class PausesRemoved(
    val view: TimelineView,
    val lines: List<TranscriptLine>,
)
