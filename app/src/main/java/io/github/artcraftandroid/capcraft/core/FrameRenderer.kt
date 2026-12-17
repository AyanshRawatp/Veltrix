package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import org.json.JSONArray
import org.json.JSONObject

internal object FrameRenderer {
    fun render(
        doc: JSONObject,
        timeline: JSONObject,
        timeUs: Long,
        width: Int,
        height: Int,
        previewEffectId: String? = null,
    ): Bitmap {
        val w = width.coerceAtLeast(2)
        val h = height.coerceAtLeast(2)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val timeSec = seconds(timeUs).coerceAtLeast(0.0)

        drawBackground(canvas, timeline, w, h)

        val tracks = timeline.optJSONArray("tracks") ?: JSONArray()
        val clips = timeline.optJSONArray("clips") ?: JSONArray()
        val mediaMap = buildMediaMap(doc)

        // Collect active layer effects to apply across picture layers
        val globalEffects = mutableListOf<JSONObject>()
        if (!previewEffectId.isNullOrEmpty()) {
            globalEffects += JSONObject().put("id", previewEffectId).put("params", JSONObject())
        }

        for (ti in 0 until tracks.length()) {
            val track = tracks.optJSONObject(ti) ?: continue
            if (!track.optBoolean("visible", true)) continue
            val trackId = track.optString("id")
            for (ci in 0 until clips.length()) {
                val clip = clips.optJSONObject(ci) ?: continue
                if (clip.optString("trackId") != trackId) continue
                val start = clip.optDouble("start", 0.0)
                val dur = clip.optDouble("duration", 0.0)
                if (timeSec < start || timeSec >= start + dur) continue
                when (clip.optString("kind")) {
                    "video", "image" -> drawVisualClip(canvas, clip, mediaMap, timeSec, w, h, globalEffects)
                    "text" -> drawTextClip(canvas, clip, w, h)
                    "shape" -> drawShapeClip(canvas, clip, w, h)
                    "layer" -> {
                        val effects = clip.optJSONArray("videoEffects")
                        if (effects != null) {
                            for (ei in 0 until effects.length()) {
                                effects.optJSONObject(ei)?.let { globalEffects += it }
                            }
                        }
                    }
                }
            }
        }

        if (globalEffects.isNotEmpty()) {
            val filter = colorFilterFor(globalEffects)
            if (filter != null) {
                val copy = out.copy(Bitmap.Config.ARGB_8888, false)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = filter }
                canvas.drawBitmap(copy, 0f, 0f, paint)
                copy.recycle()
            }
        }
        return out
    }

    private fun drawBackground(canvas: Canvas, timeline: JSONObject, w: Int, h: Int) {
        val bg = timeline.optJSONObject("extra")?.optJSONObject("capcraftBackground")
        when (bg?.optString("kind")) {
            "color" -> {
                val color = runCatching { Color.parseColor(bg.optString("color", "#000000")) }.getOrDefault(Color.BLACK)
                canvas.drawColor(color)
            }
            "image" -> {
                val path = bg.optString("path", "")
                val bmp = decodeSourceBitmap(path, "image", 0L, w, h)
                if (bmp != null) {
                    canvas.drawBitmap(bmp, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
                } else {
                    canvas.drawColor(Color.BLACK)
                }
            }
            else -> canvas.drawColor(Color.BLACK)
        }
    }

    private fun buildMediaMap(doc: JSONObject): Map<String, JSONObject> {
        val map = HashMap<String, JSONObject>()
        val media = doc.optJSONArray("media") ?: return map
        for (i in 0 until media.length()) {
            val m = media.optJSONObject(i) ?: continue
            map[m.optString("id")] = m
        }
        return map
    }

    private fun drawVisualClip(
        canvas: Canvas,
        clip: JSONObject,
        mediaMap: Map<String, JSONObject>,
        timeSec: Double,
        canvasW: Int,
        canvasH: Int,
        extraEffects: List<JSONObject>,
    ) {
        val media = mediaMap[clip.optString("mediaId")]
        val path = media?.optString("path", "").orEmpty()
        val kind = clip.optString("kind", "video")
        val start = clip.optDouble("start", 0.0)
        val speed = clip.optDouble("speed", 1.0).coerceAtLeast(0.05)
        val sourceStart = clip.optDouble("sourceStart", 0.0)
        val sourceUs = micros(sourceStart + (timeSec - start).coerceAtLeast(0.0) * speed)

        val bmp = decodeSourceBitmap(path, kind, sourceUs, canvasW, canvasH)
        val srcW = (bmp?.width ?: media?.optInt("width", canvasW) ?: canvasW).coerceAtLeast(1).toFloat()
        val srcH = (bmp?.height ?: media?.optInt("height", canvasH) ?: canvasH).coerceAtLeast(1).toFloat()

        val crop = clip.optJSONObject("crop")
        val cLeft = crop?.optDouble("left", 0.0)?.toFloat()?.coerceIn(0f, 0.9f) ?: 0f
        val cTop = crop?.optDouble("top", 0.0)?.toFloat()?.coerceIn(0f, 0.9f) ?: 0f
        val cRight = crop?.optDouble("right", 0.0)?.toFloat()?.coerceIn(0f, 0.9f) ?: 0f
        val cBottom = crop?.optDouble("bottom", 0.0)?.toFloat()?.coerceIn(0f, 0.9f) ?: 0f

        val effW = srcW * (1f - cLeft - cRight).coerceAtLeast(0.05f)
        val effH = srcH * (1f - cTop - cBottom).coerceAtLeast(0.05f)
        val fit = min(canvasW / effW, canvasH / effH)

        val scale = clip.optDouble("scale", 1.0).toFloat()
        val offsetX = clip.optDouble("offsetX", 0.0).toFloat()
        val offsetY = clip.optDouble("offsetY", 0.0).toFloat()
        val rotation = clip.optDouble("rotation", 0.0).toFloat()
        val stretchX = clip.optDouble("stretchX", 1.0).toFloat()
        val stretchY = clip.optDouble("stretchY", 1.0).toFloat()
        val opacity = clip.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f)
        val flipH = clip.optBoolean("flipH", false)
        val flipV = clip.optBoolean("flipV", false)

        val drawW = effW * fit * scale * stretchX
        val drawH = effH * fit * scale * stretchY
        val cx = (0.5f + offsetX) * canvasW
        val cy = (0.5f + offsetY) * canvasH

        val clipEffects = mutableListOf<JSONObject>()
        clip.optJSONArray("videoEffects")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { clipEffects += it }
        }
        clipEffects.addAll(extraEffects)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = (opacity * 255).roundToInt().coerceIn(0, 255)
            colorFilter = colorFilterFor(clipEffects)
        }

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(rotation)
        canvas.scale(if (flipH) -1f else 1f, if (flipV) -1f else 1f)
        val dst = RectF(-drawW / 2f, -drawH / 2f, drawW / 2f, drawH / 2f)
        if (bmp != null) {
            val src = Rect(
                (cLeft * bmp.width).roundToInt(),
                (cTop * bmp.height).roundToInt(),
                ((1f - cRight) * bmp.width).roundToInt().coerceAtLeast(1),
                ((1f - cBottom) * bmp.height).roundToInt().coerceAtLeast(1),
            )
            canvas.drawBitmap(bmp, src, dst, paint)
        } else {
            paint.color = Color.rgb(34, 42, 54)
            canvas.drawRect(dst, paint)
        }
        canvas.restore()
    }

    private fun drawTextClip(canvas: Canvas, clip: JSONObject, canvasW: Int, canvasH: Int) {
        val style = clip.optJSONObject("text") ?: return
        val content = style.optString("text", "").ifEmpty { return }
        val scale = clip.optDouble("scale", 1.0).toFloat()
        val offsetX = clip.optDouble("offsetX", 0.0).toFloat()
        val offsetY = clip.optDouble("offsetY", 0.0).toFloat()
        val rotation = clip.optDouble("rotation", 0.0).toFloat()
        val opacity = clip.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f)

        val fontSizePx = (style.optDouble("fontSize", 48.0).toFloat() / 1080f) * min(canvasW, canvasH) * scale
        val color = parseColorSafe(style.optString("color", "#FFFFFF"), Color.WHITE)
        val bg = style.optString("background", "")
        val strokeColor = parseColorSafe(style.optString("strokeColor", "#000000"), Color.BLACK)
        val strokeWidth = style.optDouble("strokeWidth", 0.0).toFloat()

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = fontSizePx.coerceAtLeast(12f)
            this.color = color
            alpha = (opacity * 255).roundToInt().coerceIn(0, 255)
            textAlign = Paint.Align.CENTER
            val bold = style.optBoolean("bold", false) || style.optInt("weight", 400) >= 600
            val italic = style.optBoolean("italic", false)
            typeface = Typeface.create(
                Typeface.DEFAULT,
                when {
                    bold && italic -> Typeface.BOLD_ITALIC
                    bold -> Typeface.BOLD
                    italic -> Typeface.ITALIC
                    else -> Typeface.NORMAL
                },
            )
        }

        val lines = content.split('\n')
        val lineHeight = paint.fontSpacing
        val totalH = lineHeight * lines.size
        val maxW = lines.maxOfOrNull { paint.measureText(it) } ?: 0f

        val cx = (0.5f + offsetX) * canvasW
        val cy = (0.5f + offsetY) * canvasH

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(rotation)

        if (bg.isNotEmpty() && bg != "none" && bg != "transparent") {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = parseColorSafe(bg, Color.argb(180, 0, 0, 0))
            }
            val padX = fontSizePx * 0.4f
            val padY = fontSizePx * 0.2f
            canvas.drawRoundRect(
                RectF(-maxW / 2f - padX, -totalH / 2f - padY, maxW / 2f + padX, totalH / 2f + padY),
                fontSizePx * 0.25f,
                fontSizePx * 0.25f,
                bgPaint,
            )
        }

        var y = -totalH / 2f - paint.ascent()
        for (line in lines) {
            if (strokeWidth > 0f) {
                val sp = Paint(paint).apply {
                    this.style = Paint.Style.STROKE
                    this.strokeWidth = strokeWidth * (fontSizePx / 48f)
                    this.color = strokeColor
                }
                canvas.drawText(line, 0f, y, sp)
            }
            canvas.drawText(line, 0f, y, paint)
            y += lineHeight
        }
        canvas.restore()
    }

    private fun drawShapeClip(canvas: Canvas, clip: JSONObject, canvasW: Int, canvasH: Int) {
        val style = clip.optJSONObject("shape") ?: JSONObject()
        val kind = style.optString("kind", "rectangle")
        val fill = parseColorSafe(style.optString("fill", "#FFFFFF"), Color.WHITE)
        val scale = clip.optDouble("scale", 0.35).toFloat()
        val offsetX = clip.optDouble("offsetX", 0.0).toFloat()
        val offsetY = clip.optDouble("offsetY", 0.0).toFloat()
        val rotation = clip.optDouble("rotation", 0.0).toFloat()
        val opacity = clip.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f)

        val size = min(canvasW, canvasH) * 0.4f * scale
        val cx = (0.5f + offsetX) * canvasW
        val cy = (0.5f + offsetY) * canvasH
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fill
            alpha = (opacity * 255).roundToInt().coerceIn(0, 255)
        }

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(rotation)
        when (kind) {
            "circle", "ellipse" -> canvas.drawOval(RectF(-size / 2f, -size / 2f, size / 2f, size / 2f), paint)
            "triangle" -> {
                val p = Path().apply {
                    moveTo(0f, -size / 2f)
                    lineTo(size / 2f, size / 2f)
                    lineTo(-size / 2f, size / 2f)
                    close()
                }
                canvas.drawPath(p, paint)
            }
            "star" -> {
                val p = Path()
                for (i in 0 until 10) {
                    val r = if (i % 2 == 0) size / 2f else size / 4.2f
                    val a = Math.toRadians(i * 36.0 - 90.0)
                    val px = (cos(a) * r).toFloat()
                    val py = (sin(a) * r).toFloat()
                    if (i == 0) p.moveTo(px, py) else p.lineTo(px, py)
                }
                p.close()
                canvas.drawPath(p, paint)
            }
            else -> canvas.drawRoundRect(RectF(-size / 2f, -size / 2f, size / 2f, size / 2f), size * 0.08f, size * 0.08f, paint)
        }
        canvas.restore()
    }

    private fun colorFilterFor(effects: List<JSONObject>): ColorMatrixColorFilter? {
        if (effects.isEmpty()) return null
        val cm = ColorMatrix()
        var touched = false
        for (fx in effects) {
            val id = fx.optString("id")
            val params = fx.optJSONObject("params") ?: JSONObject()
            when {
                id == "concat.adjust" -> {
                    val bright = params.optDouble("brightness", 0.0).toFloat() * 2.55f
                    val contrast = 1f + params.optDouble("contrast", 0.0).toFloat() / 100f
                    val sat = 1f + params.optDouble("saturation", 0.0).toFloat() / 100f
                    val temp = params.optDouble("temperature", 0.0).toFloat() / 100f
                    val m = ColorMatrix().apply { setSaturation(sat.coerceAtLeast(0f)) }
                    cm.postConcat(m)
                    val translate = (-0.5f * contrast + 0.5f) * 255f + bright
                    cm.postConcat(
                        ColorMatrix(
                            floatArrayOf(
                                contrast * (1f + temp * 0.15f), 0f, 0f, 0f, translate,
                                0f, contrast, 0f, 0f, translate,
                                0f, 0f, contrast * (1f - temp * 0.15f), 0f, translate,
                                0f, 0f, 0f, 1f, 0f,
                            ),
                        ),
                    )
                    touched = true
                }
                id.contains("mono") || id.contains("noir") || id.contains("silver") || id.contains("ink") -> {
                    cm.postConcat(ColorMatrix().apply { setSaturation(0f) })
                    touched = true
                }
                id.contains("invert") -> {
                    cm.postConcat(
                        ColorMatrix(
                            floatArrayOf(
                                -1f, 0f, 0f, 0f, 255f,
                                0f, -1f, 0f, 0f, 255f,
                                0f, 0f, -1f, 0f, 255f,
                                0f, 0f, 0f, 1f, 0f,
                            ),
                        ),
                    )
                    touched = true
                }
                id.contains("warm") || id.contains("golden") || id.contains("sunset") || id.contains("vintage") || id.contains("autumn") -> {
                    cm.postConcat(
                        ColorMatrix(
                            floatArrayOf(
                                1.12f, 0f, 0f, 0f, 8f,
                                0f, 1.03f, 0f, 0f, 4f,
                                0f, 0f, 0.88f, 0f, 0f,
                                0f, 0f, 0f, 1f, 0f,
                            ),
                        ),
                    )
                    touched = true
                }
                id.contains("cool") || id.contains("blue") || id.contains("midnight") || id.contains("cold") || id.contains("moonlight") -> {
                    cm.postConcat(
                        ColorMatrix(
                            floatArrayOf(
                                0.90f, 0f, 0f, 0f, 0f,
                                0f, 0.98f, 0f, 0f, 4f,
                                0f, 0f, 1.14f, 0f, 10f,
                                0f, 0f, 0f, 1f, 0f,
                            ),
                        ),
                    )
                    touched = true
                }
                id.contains("teal-orange") || id.contains("blockbuster") -> {
                    cm.postConcat(
                        ColorMatrix(
                            floatArrayOf(
                                1.15f, 0f, -0.05f, 0f, 6f,
                                0f, 1.02f, 0.04f, 0f, 0f,
                                -0.05f, 0.05f, 1.08f, 0f, 8f,
                                0f, 0f, 0f, 1f, 0f,
                            ),
                        ),
                    )
                    touched = true
                }
                id.contains("vivid") || id.contains("pop") -> {
                    cm.postConcat(ColorMatrix().apply { setSaturation(1.35f) })
                    touched = true
                }
            }
        }
        return if (touched) ColorMatrixColorFilter(cm) else null
    }

    private fun parseColorSafe(hex: String, fallback: Int): Int {
        if (hex.isBlank()) return fallback
        return runCatching { Color.parseColor(if (hex.startsWith("#")) hex else "#$hex") }.getOrDefault(fallback)
    }
}
