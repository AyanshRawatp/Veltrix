package io.github.artcraftandroid.capcraft.core

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

internal object EngineState {
    @Volatile var filesDir: File? = null
    @Volatile var cacheDir: File? = null
    @Volatile var projectsDir: File? = null
    @Volatile var trashDir: File? = null
    @Volatile var modelsDir: File? = null

    val linkage = AtomicBoolean(true)
    val customLooks = CopyOnWriteArrayList<PackageInfo>()
    val speechCancelled = AtomicBoolean(false)
    val enhanceCancelled = AtomicBoolean(false)
    val stabilizeCancelled = AtomicBoolean(false)
    val slowMoCancelled = AtomicBoolean(false)
    val deflickerCancelled = AtomicBoolean(false)
    val isolateVoiceCancelled = AtomicBoolean(false)
    val motionBlurCancelled = AtomicBoolean(false)
    val trackingCancelled = AtomicBoolean(false)

    fun requireProjects(): File = projectsDir ?: throw MobileException.NotStarted()
    fun requireTrash(): File = trashDir?.apply { mkdirs() } ?: throw MobileException.NotStarted()
    fun requireCache(): File = cacheDir ?: throw MobileException.NotStarted()
    fun requireModels(): File = modelsDir?.apply { mkdirs() } ?: throw MobileException.NotStarted()
}

internal fun even(v: UInt): UInt = (v.coerceAtLeast(2u) / 2u) * 2u

internal fun micros(seconds: Double): Long =
    if (seconds.isFinite()) Math.round(seconds * 1_000_000.0) else 0L

internal fun seconds(us: Long): Double = us.toDouble() / 1_000_000.0

fun init(filesDir: String, cacheDir: String) {
    val root = File(filesDir)
    val projects = File(root, "projects").apply { mkdirs() }
    val trash = File(root, "trash").apply { mkdirs() }
    val models = File(root, "engine/data").apply { mkdirs() }
    val cache = File(cacheDir).apply { mkdirs() }
    EngineState.filesDir = root
    EngineState.cacheDir = cache
    EngineState.projectsDir = projects
    EngineState.trashDir = trash
    EngineState.modelsDir = models
}

fun engineVersion(): String = "0.0.4-beta"

fun trimMemory() {
    MediaCache.clear()
}

fun exportPath(name: String): String {
    val folder = File(EngineState.requireCache(), "exports").apply { mkdirs() }
    return File(folder, name).absolutePath
}

fun modelsFolder(): String = EngineState.requireModels().absolutePath

private const val MANIFEST = "concat.json"
private const val COVER = "cover.jpg"
private const val TRASHED_AT = "trashed-at"
private const val TRASH_DAYS_MS = 30L * 24L * 3600L * 1000L

private fun isProjectDir(dir: File): Boolean = dir.isDirectory && File(dir, MANIFEST).isFile

private fun folderSize(file: File): Long {
    if (!file.exists()) return 0L
    if (file.isFile) return file.length()
    return file.listFiles()?.sumOf { folderSize(it) } ?: 0L
}

internal fun defaultDocument(name: String, width: UInt, height: UInt, fps: UInt): JSONObject {
    val mainTrack = JSONObject()
        .put("id", "t1")
        .put("name", "Main")
        .put("muted", false)
        .put("visible", true)
    val video = JSONObject()
        .put("width", even(width).toInt())
        .put("height", even(height).toInt())
        .put("rateNum", fps.coerceAtLeast(1u).toLong())
        .put("rateDen", 1L)
    val timeline = JSONObject()
        .put("id", "tl1")
        .put("video", video)
        .put("tracks", JSONArray().put(mainTrack))
        .put("clips", JSONArray())
        .put("extra", JSONObject())
    return JSONObject()
        .put("name", name.trim())
        .put("activeTimelineId", "tl1")
        .put("media", JSONArray())
        .put("fonts", JSONArray())
        .put("timelines", JSONArray().put(timeline))
}

internal fun readDocument(folder: File): JSONObject {
    val file = File(folder, MANIFEST)
    if (!file.isFile) throw MobileException.Failed("${folder.absolutePath} holds no project")
    return runCatching { JSONObject(file.readText()) }
        .getOrElse { throw MobileException.Failed("Could not read project: ${it.message}") }
}

internal fun writeDocument(folder: File, doc: JSONObject) {
    folder.mkdirs()
    val tmp = File(folder, "$MANIFEST.tmp")
    val dst = File(folder, MANIFEST)
    tmp.writeText(doc.toString())
    if (!tmp.renameTo(dst)) {
        dst.writeText(doc.toString())
        tmp.delete()
    }
}

private fun summaryOf(folder: File): ProjectSummary {
    val doc = readDocument(folder)
    val name = doc.optString("name", "")
    val timelines = doc.optJSONArray("timelines")
    val activeId = doc.optString("activeTimelineId", "")
    var timeline: JSONObject? = null
    if (timelines != null) {
        for (i in 0 until timelines.length()) {
            val tl = timelines.optJSONObject(i) ?: continue
            if (timeline == null || tl.optString("id") == activeId) timeline = tl
        }
    }
    val video = timeline?.optJSONObject("video")
    val w = (video?.optInt("width", 1080) ?: 1080).coerceAtLeast(2).toUInt()
    val h = (video?.optInt("height", 1920) ?: 1920).coerceAtLeast(2).toUInt()
    var durationSec = 0.0
    val clips = timeline?.optJSONArray("clips")
    if (clips != null) {
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            val end = c.optDouble("start", 0.0) + c.optDouble("duration", 0.0)
            if (end > durationSec) durationSec = end
        }
    }
    val manifest = File(folder, MANIFEST)
    val cover = File(folder, COVER)
    return ProjectSummary(
        path = folder.absolutePath,
        name = name,
        width = w,
        height = h,
        durationUs = micros(durationSec),
        modifiedMs = manifest.lastModified(),
        sizeBytes = folderSize(folder),
        cover = if (cover.isFile) cover.absolutePath else null,
    )
}

private fun freshProjectFolder(root: File): File {
    val base = System.currentTimeMillis()
    for (i in 0L until 1000L) {
        val candidate = File(root, "p${base + i}")
        if (!candidate.exists() && candidate.mkdirs()) return candidate
    }
    throw MobileException.Failed("Could not create project folder.")
}

private fun freePlace(parent: File, name: String): File {
    val first = File(parent, name)
    if (!first.exists()) return first
    for (n in 2..1000) {
        val candidate = File(parent, "$name-$n")
        if (!candidate.exists()) return candidate
    }
    return first
}

fun listProjects(): List<ProjectSummary> {
    val root = EngineState.requireProjects()
    return root.listFiles()
        .orEmpty()
        .filter { isProjectDir(it) }
        .mapNotNull { runCatching { summaryOf(it) }.getOrNull() }
        .sortedByDescending { it.modifiedMs }
}

fun projectSummary(path: String): ProjectSummary = summaryOf(File(path))

fun createProject(name: String, width: UInt, height: UInt, fps: UInt): ProjectSummary {
    val folder = freshProjectFolder(EngineState.requireProjects())
    writeDocument(folder, defaultDocument(name, width, height, fps))
    return summaryOf(folder)
}

fun renameProject(path: String, name: String): ProjectSummary {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) throw MobileException.Failed("A project needs a name.")
    val folder = File(path)
    val doc = readDocument(folder)
    doc.put("name", trimmed)
    writeDocument(folder, doc)
    return summaryOf(folder)
}

private fun copyTree(from: File, to: File, skipDir: File?) {
    to.mkdirs()
    for (child in from.listFiles().orEmpty()) {
        if (skipDir != null && child.canonicalPath == skipDir.canonicalPath) continue
        val dst = File(to, child.name)
        if (child.isDirectory) copyTree(child, dst, skipDir)
        else child.copyTo(dst, overwrite = true)
    }
}

fun duplicateProject(path: String, name: String): ProjectSummary {
    val from = File(path)
    val to = freshProjectFolder(EngineState.requireProjects())
    copyTree(from, to, File(from, "cache"))
    val manifest = File(to, MANIFEST)
    if (manifest.isFile) {
        val replaced = manifest.readText().replace(from.absolutePath, to.absolutePath)
        val doc = JSONObject(replaced)
        doc.put("name", name.trim())
        writeDocument(to, doc)
    }
    return summaryOf(to)
}

fun deleteProject(path: String) {
    val folder = File(path)
    if (folder.exists() && !folder.deleteRecursively()) {
        throw MobileException.Failed("Could not delete project.")
    }
}

fun trashProject(path: String) {
    val folder = File(path)
    val trash = EngineState.requireTrash()
    val dest = freePlace(trash, folder.name)
    if (!folder.renameTo(dest)) {
        copyTree(folder, dest, null)
        folder.deleteRecursively()
    }
    File(dest, TRASHED_AT).writeText(System.currentTimeMillis().toString())
}

fun listTrash(): List<ProjectSummary> {
    val trash = EngineState.requireTrash()
    val oldest = System.currentTimeMillis() - TRASH_DAYS_MS
    val out = mutableListOf<Pair<Long, ProjectSummary>>()
    for (dir in trash.listFiles().orEmpty()) {
        if (!isProjectDir(dir)) continue
        val at = runCatching { File(dir, TRASHED_AT).readText().trim().toLong() }.getOrDefault(System.currentTimeMillis())
        if (at < oldest) {
            dir.deleteRecursively()
            continue
        }
        runCatching { summaryOf(dir) }.getOrNull()?.let { out += at to it }
    }
    return out.sortedByDescending { it.first }.map { it.second }
}

fun restoreProject(path: String): ProjectSummary {
    val folder = File(path)
    val dest = freePlace(EngineState.requireProjects(), folder.name)
    if (!folder.renameTo(dest)) {
        copyTree(folder, dest, null)
        folder.deleteRecursively()
    }
    File(dest, TRASHED_AT).delete()
    return summaryOf(dest)
}

fun mediaFolder(path: String): String = File(path, "media").apply { mkdirs() }.absolutePath

fun packages(kind: String): List<PackageInfo> {
    val base = BuiltInPackages.all.filter { it.kind == kind }
    return if (kind == "filter") base + EngineState.customLooks else base
}

fun fontFaces(): List<FontFace> {
    val systemFonts = File("/system/fonts")
    val candidates = listOf(
        "Roboto" to "Roboto-Regular.ttf",
        "Roboto Condensed" to "RobotoCondensed-Regular.ttf",
        "Noto Serif" to "NotoSerif-Regular.ttf",
        "Droid Sans Mono" to "DroidSansMono.ttf",
        "Dancing Script" to "DancingScript-Regular.ttf",
        "Coming Soon" to "ComingSoon.ttf",
        "Carrois Gothic" to "CarroisGothicSC-Regular.ttf",
        "Cutive Mono" to "CutiveMono.ttf",
    )
    val faces = mutableListOf<FontFace>()
    for ((family, fileName) in candidates) {
        val f = File(systemFonts, fileName)
        if (f.isFile) faces += FontFace(family, f.absolutePath)
    }
    if (faces.isEmpty()) {
        systemFonts.listFiles { f -> f.extension.equals("ttf", true) && !f.name.contains("-") }
            .orEmpty()
            .take(8)
            .forEach { f -> faces += FontFace(f.nameWithoutExtension, f.absolutePath) }
    }
    return faces
}

fun importLook(path: String): String {
    val f = File(path)
    if (!f.isFile || !f.name.endsWith(".cube", ignoreCase = true)) {
        throw MobileException.Failed("That file is not a .cube table.")
    }
    val slug = f.nameWithoutExtension.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "look" }
    val id = "user.$slug"
    EngineState.customLooks.removeAll { it.id == id }
    EngineState.customLooks.add(
        PackageInfo(
            id = id,
            name = f.nameWithoutExtension,
            kind = "filter",
            category = "Imported",
            shelves = listOf("Imported"),
            intensity = "amount",
            params = listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 100.0, 1.0, "%")),
        ),
    )
    return id
}

fun removeLook(id: String) {
    if (!id.startsWith("user.")) throw MobileException.Failed("$id is not an imported look")
    EngineState.customLooks.removeAll { it.id == id }
}

fun setLinkage(on: Boolean) {
    EngineState.linkage.set(on)
}

fun linkageOn(): Boolean = EngineState.linkage.get()

fun captionModels(): List<SpeechModel> = listOf(
    SpeechModel("whisper-tiny", "Tiny (fast)", "whisper", 78_000_000uL, false),
    SpeechModel("whisper-base", "Base (balanced)", "whisper", 148_000_000uL, false),
)

fun voiceModels(): List<SpeechModel> = listOf(
    SpeechModel("kokoro-v1", "Kokoro", "kokoro", 92_000_000uL, false),
)

fun voices(): List<Voice> = listOf(
    Voice(0, "Nova", "kokoro"),
    Voice(1, "Alloy", "kokoro"),
    Voice(2, "Echo", "kokoro"),
    Voice(3, "Sol", "kokoro"),
)

fun downloadSpeechModel(id: String, family: String, listener: SpeechListener) {
    listener.onFailed("Offline speech models require the native Rust/ONNX runtime build.")
}

fun cancelSpeech() {
    EngineState.speechCancelled.set(true)
}

fun cancelEnhance() {
    EngineState.enhanceCancelled.set(true)
}

fun cancelStabilize() {
    EngineState.stabilizeCancelled.set(true)
}

fun cancelSmoothSlowMotion() {
    EngineState.slowMoCancelled.set(true)
}

fun cancelDeflicker() {
    EngineState.deflickerCancelled.set(true)
}

fun cancelIsolateVoice() {
    EngineState.isolateVoiceCancelled.set(true)
}

fun cancelMotionBlur() {
    EngineState.motionBlurCancelled.set(true)
}

fun cancelTracking() {
    EngineState.trackingCancelled.set(true)
}
