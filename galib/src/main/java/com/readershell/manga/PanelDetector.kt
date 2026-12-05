package com.readershell.manga

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * On-device counterpart of GaLib's panel_detection.py.
 *
 * Results are content-addressed by the exact page bytes (after optional crop).
 * The model is opened only when a page has no cached result, so every local CBZ
 * remains readable in guided mode with no connection and inference happens at
 * most once for each distinct page/crop combination.
 */
internal class PanelDetector(private val context: Context) {
    private val cacheDir by lazy { File(context.filesDir, "panel-cache").apply { mkdirs() } }
    private val environment by lazy { OrtEnvironment.getEnvironment() }
    private val session: OrtSession by lazy {
        val model = context.assets.open(MODEL_ASSET).use { it.readBytes() }
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            options.setInterOpNumThreads(1)
            environment.createSession(model, options)
        }
    }

    /**
     * Return {"frames":[...]}, preferring the durable cache and otherwise
     * running local inference over these exact bytes.
     */
    fun framesJson(page: ByteArray): String {
        val cache = cacheFile(page)
        synchronized(cacheLock) {
            readValid(cache)?.let { return it }
        }

        synchronized(inferenceLock) {
            // Another nearby prefetch may have filled the cache while this
            // request was waiting for the single inference slot.
            synchronized(cacheLock) {
                readValid(cache)?.let { return it }
            }
            val detected = encode(detect(page))
            synchronized(cacheLock) { writeAtomically(cache, detected) }
            return detected
        }
    }

    private fun detect(data: ByteArray): List<PanelBox> {
        val source = BitmapFactory.decodeByteArray(data, 0, data.size)
            ?: throw IllegalArgumentException("page is not a decodable image")
        val ratio = INPUT_SIZE.toFloat() / max(source.width, source.height)
        val width = max(1, (source.width * ratio).roundToInt())
        val height = max(1, (source.height * ratio).roundToInt())
        val scaled = Bitmap.createScaledBitmap(source, width, height, true)
        val x = (INPUT_SIZE - width) / 2
        val y = (INPUT_SIZE - height) / 2
        val canvasBitmap = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
        Canvas(canvasBitmap).apply {
            drawColor(Color.rgb(114, 114, 114))
            drawBitmap(scaled, x.toFloat(), y.toFloat(), null)
        }
        if (scaled !== source) scaled.recycle()
        source.recycle()

        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        canvasBitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        canvasBitmap.recycle()
        val input = ByteBuffer.allocateDirect(pixels.size * 3 * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        for (pixel in pixels) input.put(((pixel shr 16) and 0xff) / 255f)
        for (pixel in pixels) input.put(((pixel shr 8) and 0xff) / 255f)
        for (pixel in pixels) input.put((pixel and 0xff) / 255f)
        input.rewind()

        val tensor = OnnxTensor.createTensor(
            environment,
            input,
            longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong()),
        )
        val channels = tensor.use { value ->
            session.run(mapOf(session.inputNames.first() to value)).use { result ->
                @Suppress("UNCHECKED_CAST")
                val output = result[0].value as Array<Array<FloatArray>>
                output[0]
            }
        }
        require(channels.size >= 6) { "unexpected panel model output (${channels.size} channels)" }

        val candidates = ArrayList<Candidate>()
        for (i in channels[0].indices) {
            val panelScore = channels[4][i]
            val bubbleScore = channels[5][i]
            val score = max(panelScore, bubbleScore)
            if (score <= CONFIDENCE) continue
            val cx = channels[0][i]
            val cy = channels[1][i]
            val w = channels[2][i]
            val h = channels[3][i]
            val box = PanelBox(
                ((cx - w / 2 - x) / width).coerceIn(0f, 1f),
                ((cy - h / 2 - y) / height).coerceIn(0f, 1f),
                ((cx + w / 2 - x) / width).coerceIn(0f, 1f),
                ((cy + h / 2 - y) / height).coerceIn(0f, 1f),
            )
            candidates += Candidate(box, bubbleScore > panelScore, score)
        }

        val panels = ArrayList<PanelBox>()
        val bubbles = ArrayList<PanelBox>()
        for (candidate in candidates.sortedByDescending { it.score }) {
            val group = if (candidate.bubble) bubbles else panels
            if (candidate.box.area >= MIN_AREA && group.all { iou(candidate.box, it) <= MAX_IOU }) {
                group += candidate.box
            }
        }

        val ordered = readingOrder(panels)
        val frames = ordered.toMutableList()
        if (ordered.isNotEmpty()) {
            for (bubble in bubbles) {
                val owner = ordered.indices.maxByOrNull { overlap(bubble, ordered[it]) } ?: continue
                if (overlap(bubble, ordered[owner]) > 0.2f * bubble.area) {
                    val panel = frames[owner]
                    frames[owner] = PanelBox(
                        min(panel.left, bubble.left), min(panel.top, bubble.top),
                        max(panel.right, bubble.right), max(panel.bottom, bubble.bottom),
                    )
                }
            }
        }
        return frames
    }

    private fun cacheFile(page: ByteArray): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(page)
            .joinToString("") { "%02x".format(it) }
        return File(cacheDir, "v1-$hash.json")
    }

    private fun readValid(file: File): String? = runCatching { normalize(file.readText()) }.getOrNull()

    private fun normalize(raw: String): String? = runCatching {
        val json = JSONObject(raw)
        if (json.optJSONArray("frames") == null) return@runCatching null
        json.toString()
    }.getOrNull()

    private fun writeAtomically(file: File, value: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, "${file.name}.tmp")
            temporary.writeText(value)
            if (!temporary.renameTo(file)) {
                file.writeText(value)
                temporary.delete()
            }
        }
    }

    private fun encode(frames: List<PanelBox>): String {
        val items = JSONArray()
        for (box in frames) {
            items.put(JSONArray(listOf(box.left, box.top, box.right, box.bottom)))
        }
        return JSONObject().put("frames", items).toString()
    }

    private data class Candidate(val box: PanelBox, val bubble: Boolean, val score: Float)

    companion object {
        private const val MODEL_ASSET = "models/panel-bubble-1024.onnx"
        private const val INPUT_SIZE = 1024
        private const val CONFIDENCE = 0.35f
        private const val MIN_AREA = 0.001f
        private const val MAX_IOU = 0.45f
        private val cacheLock = Any()
        private val inferenceLock = Any()

        internal fun readingOrder(boxes: List<PanelBox>): List<PanelBox> {
            if (boxes.size < 2) return boxes
            for (axis in 1 downTo 0) {
                val ordered = boxes.sortedBy { it.start(axis) }
                var end = ordered.first().end(axis)
                for (i in 1 until ordered.size) {
                    val box = ordered[i]
                    if (box.start(axis) >= end - 0.012f) {
                        var first = ordered.subList(0, i)
                        var second = ordered.subList(i, ordered.size)
                        if (axis == 0) {
                            val swap = first
                            first = second
                            second = swap
                        }
                        return readingOrder(first) + readingOrder(second)
                    }
                    end = max(end, box.end(axis))
                }
            }
            val top = boxes.minOf { it.top }
            val first = boxes.filter { it.top < top + 0.09f }.maxBy { it.right }
            val remaining = boxes.toMutableList().apply { removeAt(indexOf(first)) }
            return listOf(first) + readingOrder(remaining)
        }

        private fun iou(a: PanelBox, b: PanelBox): Float {
            val intersection = overlap(a, b)
            return intersection / (a.area + b.area - intersection)
        }

        private fun overlap(a: PanelBox, b: PanelBox): Float =
            max(0f, min(a.right, b.right) - max(a.left, b.left)) *
                max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
    }
}

internal data class PanelBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val area: Float get() = max(0f, right - left) * max(0f, bottom - top)
    fun start(axis: Int): Float = if (axis == 0) left else top
    fun end(axis: Int): Float = if (axis == 0) right else bottom
}
