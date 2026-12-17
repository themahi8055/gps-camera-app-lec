/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.jetpackcamera.photostamp

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.net.Uri
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import com.google.jetpackcamera.core.camera.postprocess.ImagePostProcessor
import com.google.jetpackcamera.data.media.MediaRepository
import com.google.jetpackcamera.di.IODispatcher
import com.google.jetpackcamera.settings.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.tan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adds a professional GPS/date stamp to saved photos when "Stamp photo" is enabled.
 *
 * The stamp is best effort: missing location, address, or map data is omitted (never faked),
 * and any failure is logged without failing the capture. Original EXIF metadata is preserved.
 */
@Singleton
class StampPhotoImagePostProcessor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val mediaRepository: MediaRepository,
    private val locationResolver: StampPhotoLocationResolver,
    @IODispatcher private val ioContext: CoroutineDispatcher
) : ImagePostProcessor {
    private val mapCache = object : LruCache<String, Bitmap>(MAX_CACHED_MAPS) {}
    private val tileCache = object : LruCache<String, Bitmap>(MAX_CACHED_TILES) {}

    override suspend fun postProcessImage(uri: Uri) {
        if (!settingsRepository.getCurrentDefaultCameraAppSettings().stampPhotoEnabled) return
        withContext(ioContext) {
            try {
                stamp(uri)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                Log.w(TAG, "Skipping photo stamp", e)
            }
        }
    }

    private suspend fun stamp(uri: Uri) {
        val originalBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return
        val originalExif = try {
            ExifInterface(ByteArrayInputStream(originalBytes))
        } catch (_: IOException) {
            null
        }

        val decoded = BitmapFactory.decodeByteArray(originalBytes, 0, originalBytes.size) ?: return
        val orientation = originalExif?.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        ) ?: ExifInterface.ORIENTATION_NORMAL
        val upright = rotateForExif(decoded, orientation)
        val working = if (upright.isMutable && upright.config == Bitmap.Config.ARGB_8888) {
            upright
        } else {
            upright.copy(Bitmap.Config.ARGB_8888, true).also {
                if (it !== upright) upright.recycle()
            }
        }

        val location = locationResolver.currentLocation()
        val latLon = location?.let { it.latitude to it.longitude } ?: originalExif?.latLongOrNull()
        if (latLon == null) Log.i(TAG, "Map omitted: no coords")
        val address = latLon?.let { (lat, lon) -> addressFor(lat, lon) }
        val map = latLon?.let { (lat, lon) -> mapFor(lat, lon) }

        drawStamp(working, originalExif, location, latLon, address, map)

        val compressed = ByteArrayOutputStream().use { output ->
            working.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
            output.toByteArray()
        }

        val tempFile = File.createTempFile("jca_stamp_", ".jpg", context.cacheDir)
        try {
            FileOutputStream(tempFile).use { it.write(compressed) }
            copyExif(originalExif, tempFile)
            tempFile.inputStream().use { input ->
                openOutputStream(context.contentResolver, uri).use { output ->
                    input.copyTo(output)
                }
            }
            mediaRepository.notifyMediaContentUpdated(uri)
            Log.i(TAG, "Stamp written; stamped bytes saved and viewer refresh signaled for $uri")
        } finally {
            tempFile.delete()
        }
    }

    private fun openOutputStream(contentResolver: ContentResolver, uri: Uri) =
        try {
            contentResolver.openOutputStream(uri, "wt")
        } catch (_: IOException) {
            null
        } ?: contentResolver.openOutputStream(uri)
            ?: throw IOException("Could not open saved photo for stamping")

    private fun rotateForExif(source: Bitmap, orientation: Int): Bitmap {
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> return source
        }
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            .also {
                if (it !== source) source.recycle()
            }
    }

    private fun ExifInterface.latLongOrNull(): Pair<Double, Double>? {
        val latLong = FloatArray(2)
        if (!getLatLong(latLong)) return null
        if (latLong[0] == 0.0f && latLong[1] == 0.0f) return null
        return latLong[0].toDouble() to latLong[1].toDouble()
    }

    private fun drawStamp(
        bitmap: Bitmap,
        exif: ExifInterface?,
        location: Location?,
        latLon: Pair<Double, Double>?,
        address: String?,
        map: Bitmap?
    ) {
        val canvas = Canvas(bitmap)
        val width = bitmap.width.toFloat()
        val height = bitmap.height.toFloat()
        val minDim = minOf(width, height)
        val scale = (minDim / REFERENCE_MIN_DIMENSION).coerceIn(MIN_SCALE, MAX_SCALE)

        val margin = (OUTER_MARGIN * scale)
        val innerPad = (INNER_PADDING * scale)
        val mapSize = (MAP_SIZE * scale)
        val mapRadius = (MAP_RADIUS * scale)
        val lineGap = (LINE_GAP * scale)
        val blockGap = (BLOCK_GAP * scale)
        val iconGap = (ICON_GAP * scale)

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = TITLE_TEXT_SIZE * scale
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(LABEL_ALPHA, 255, 255, 255)
            textSize = DETAIL_TEXT_SIZE * scale
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }
        val valuePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = DETAIL_TEXT_SIZE * scale
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }
        val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = (2f * scale).coerceAtLeast(1.5f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        val timestamp = exif?.let(::timestampFromExif) ?: formattedNow()
        val detailLines = buildList {
            if (latLon != null) {
                val coords = String.format(
                    Locale.US,
                    "%.5f, %.5f",
                    latLon.first,
                    latLon.second
                )
                add(StampLine(StampIcon.GPS, "GPS", coords))
                buildAccuracyAltitude(location, exif)?.let {
                    add(StampLine(StampIcon.DETAILS, "Details", it))
                }
                if (!address.isNullOrBlank()) {
                    add(StampLine(StampIcon.ADDRESS, "Address", address.trim()))
                }
            }
        }

        val hasMap = map != null
        val textLeftBase = margin + innerPad + if (hasMap) (mapSize + innerPad) else 0f
        val textRight = width - margin - innerPad

        val capturedLabel = "CAPTURED"
        val capturedLabelHeight = labelPaint.fontMetrics.run { descent - ascent }
        val titleHeight = titlePaint.fontMetrics.run { descent - ascent }
        val detailHeight = valuePaint.fontMetrics.run { descent - ascent }
        val captionGap = CAPTION_GAP * scale
        val iconSize = detailHeight * 0.92f
        var textBlockHeight = capturedLabelHeight + captionGap + titleHeight
        detailLines.forEachIndexed { index, _ ->
            textBlockHeight += (if (index == 0) blockGap else lineGap) + detailHeight
        }

        val mapBlockHeight = if (hasMap) mapSize else 0f
        val contentHeight = maxOf(textBlockHeight, mapBlockHeight)
        val cardHeight = contentHeight + innerPad * 2
        val cardTop = (height - margin - cardHeight).coerceAtLeast(margin)
        val cardRect = RectF(margin, cardTop, width - margin, cardTop + cardHeight)

        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(CARD_ALPHA, 18, 18, 18)
            style = Paint.Style.FILL
        }
        val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(CARD_BORDER_ALPHA, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = (1f * scale).coerceAtLeast(1f)
        }
        val corner = CARD_RADIUS * scale
        canvas.drawRoundRect(cardRect, corner, corner, cardPaint)
        canvas.drawRoundRect(cardRect, corner, corner, cardBorderPaint)

        if (hasMap && map != null) {
            val mapLeft = cardRect.left + innerPad
            val mapTop = cardRect.top + (cardRect.height() - mapSize) / 2f
            val mapRect = RectF(mapLeft, mapTop, mapLeft + mapSize, mapTop + mapSize)
            drawRoundedBitmap(canvas, map, mapRect, mapRadius, scale)
            Log.i(
                TAG,
                "Map drawn: ${map.width}x${map.height} into " +
                    "${mapRect.width().roundToInt()}x${mapRect.height().roundToInt()}"
            )
        }

        val textTop = cardRect.top + (cardRect.height() - textBlockHeight) / 2f
        val capturedBaseline = textTop - labelPaint.fontMetrics.ascent
        val iconLeft = textLeftBase
        val timeIconTop = textTop + capturedLabelHeight + captionGap + (titleHeight - iconSize) / 2f
        drawStampIcon(canvas, StampIcon.CAPTURED, iconLeft, timeIconTop, iconSize, iconPaint)

        val timeTextX = iconLeft + iconSize + iconGap
        canvas.drawText(capturedLabel, timeTextX, capturedBaseline, labelPaint)

        val titleTop = textTop + capturedLabelHeight + captionGap
        var y = titleTop - titlePaint.fontMetrics.ascent
        val titleAvailable = (textRight - timeTextX).coerceAtLeast(24f * scale)
        canvas.drawText(
            ellipsize(timestamp, titlePaint, titleAvailable),
            timeTextX,
            y,
            titlePaint
        )

        detailLines.forEachIndexed { index, line ->
            y += (if (index == 0) blockGap else lineGap) + detailHeight
            val lineTop = y + valuePaint.fontMetrics.ascent
            drawStampIcon(canvas, line.icon, iconLeft, lineTop, iconSize, iconPaint)
            val labelX = iconLeft + iconSize + iconGap
            val label = "${line.label}  "
            val labelWidth = labelPaint.measureText(label)
            val valueX = labelX + labelWidth
            val available = (textRight - valueX).coerceAtLeast(24f * scale)
            canvas.drawText(label, labelX, y, labelPaint)
            canvas.drawText(ellipsize(line.value, valuePaint, available), valueX, y, valuePaint)
        }
    }

    private enum class StampIcon { CAPTURED, GPS, DETAILS, ADDRESS }

    private data class StampLine(val icon: StampIcon, val label: String, val value: String)

    private fun drawStampIcon(
        canvas: Canvas,
        icon: StampIcon,
        left: Float,
        top: Float,
        size: Float,
        paint: Paint
    ) {
        val cx = left + size / 2f
        val cy = top + size / 2f
        val r = size * 0.42f
        when (icon) {
            StampIcon.CAPTURED -> {
                // Calendar body plus a small clock: date and time in one vector glyph.
                val calLeft = cx - r
                val calRight = cx + r * 0.58f
                val calTop = cy - r * 0.82f
                val calBottom = cy + r * 0.92f
                val radius = r * 0.16f
                canvas.drawRoundRect(RectF(calLeft, calTop, calRight, calBottom), radius, radius, paint)
                canvas.drawLine(calLeft, calTop + r * 0.34f, calRight, calTop + r * 0.34f, paint)
                canvas.drawLine(cx - r * 0.55f, calTop - r * 0.2f, cx - r * 0.55f, calTop + r * 0.12f, paint)
                canvas.drawLine(cx + r * 0.15f, calTop - r * 0.2f, cx + r * 0.15f, calTop + r * 0.12f, paint)
                val clockCx = cx + r * 0.44f
                val clockCy = cy + r * 0.4f
                val clockR = r * 0.48f
                canvas.drawCircle(clockCx, clockCy, clockR, paint)
                canvas.drawLine(clockCx, clockCy, clockCx, clockCy - clockR * 0.5f, paint)
                canvas.drawLine(clockCx, clockCy, clockCx + clockR * 0.42f, clockCy, paint)
            }
            StampIcon.GPS -> {
                canvas.drawCircle(cx, cy, r, paint)
                canvas.drawCircle(cx, cy, r * 0.18f, paint)
                canvas.drawLine(cx - r * 1.15f, cy, cx - r * 0.35f, cy, paint)
                canvas.drawLine(cx + r * 0.35f, cy, cx + r * 1.15f, cy, paint)
                canvas.drawLine(cx, cy - r * 1.15f, cx, cy - r * 0.35f, paint)
                canvas.drawLine(cx, cy + r * 0.35f, cx, cy + r * 1.15f, paint)
            }
            StampIcon.DETAILS -> {
                canvas.drawCircle(cx, cy, r, paint)
                canvas.drawLine(cx, cy - r * 0.1f, cx, cy + r * 0.45f, paint)
                val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = paint.color
                    style = Paint.Style.FILL
                }
                canvas.drawCircle(cx, cy - r * 0.45f, paint.strokeWidth * 0.6f, dotPaint)
            }
            StampIcon.ADDRESS -> {
                val headCy = cy - r * 0.2f
                val headR = r * 0.62f
                canvas.drawCircle(cx, headCy, headR, paint)
                val tail = Path().apply {
                    moveTo(cx - headR * 0.75f, headCy + headR * 0.55f)
                    lineTo(cx + headR * 0.75f, headCy + headR * 0.55f)
                    lineTo(cx, cy + r)
                    close()
                }
                canvas.drawPath(tail, paint)
                canvas.drawCircle(cx, headCy, headR * 0.32f, paint)
            }
        }
    }

    private fun buildAccuracyAltitude(location: Location?, exif: ExifInterface?): String? {
        val parts = mutableListOf<String>()
        val accuracy = location?.takeIf { it.hasAccuracyCompat() }?.accuracy
        if (accuracy != null) {
            parts += "Accuracy ±${accuracy.roundToInt()} m"
        }
        val altitudeMeters = when {
            location != null && location.hasAltitude() -> location.altitude
            else -> {
                val exifAltitude = exif?.getAltitude(Double.NaN)
                if (exifAltitude != null && !exifAltitude.isNaN()) exifAltitude else null
            }
        }
        if (altitudeMeters != null) {
            parts += "Alt ${altitudeMeters.roundToInt()} m"
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("   •   ")
    }

    private fun drawRoundedBitmap(
        canvas: Canvas,
        bitmap: Bitmap,
        dest: RectF,
        radius: Float,
        scale: Float
    ) {
        val path = Path().apply { addRoundRect(dest, radius, radius, Path.Direction.CW) }
        val save = canvas.save()
        canvas.clipPath(path)
        canvas.drawBitmap(bitmap, null, dest, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        canvas.restoreToCount(save)

        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(MAP_BORDER_ALPHA, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = (1f * scale).coerceAtLeast(1f)
        }
        canvas.drawRoundRect(dest, radius, radius, border)
    }

    private fun timestampFromExif(exif: ExifInterface): String? {
        val raw = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
            ?: return null
        return try {
            val parsed = SimpleDateFormat(EXIF_DATE_FORMAT, Locale.US).parse(raw) ?: return null
            SimpleDateFormat(DISPLAY_DATE_FORMAT, Locale.getDefault()).format(parsed)
        } catch (_: Exception) {
            null
        }
    }

    private fun formattedNow(): String =
        SimpleDateFormat(DISPLAY_DATE_FORMAT, Locale.getDefault()).format(System.currentTimeMillis())

    @Suppress("DEPRECATION")
    private fun addressFor(lat: Double, lon: Double): String? {
        return try {
            if (!Geocoder.isPresent()) return null
            val geocoder = Geocoder(context, Locale.getDefault())
            val addresses: List<Address>? = geocoder.getFromLocation(lat, lon, 1)
            val line = addresses?.firstOrNull()?.getAddressLine(0)?.trim().orEmpty()
            line.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun mapFor(lat: Double, lon: Double): Bitmap? {
        val key = String.format(Locale.US, "%.5f,%.5f", lat, lon)
        cachedMap(key)?.let { cached ->
            Log.i(TAG, "Map drawn from cache: ${cached.width}x${cached.height}")
            return cached
        }

        val tilesPerSide = 1 shl MAP_ZOOM
        val latRad = Math.toRadians(lat)
        val rawX = ((lon + 180.0) / 360.0) * tilesPerSide
        val rawY = ((1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0) * tilesPerSide
        val centerX = rawX.toInt().coerceIn(0, tilesPerSide - 1)
        val centerY = rawY.toInt().coerceIn(0, tilesPerSide - 1)
        val offsetX = (rawX - centerX) * TILE_SIZE
        val offsetY = (rawY - centerY) * TILE_SIZE

        val omitReason = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val onOmit: (String) -> Unit = { reason -> omitReason.compareAndSet(null, reason) }

        val stitchedSize = TILE_GRID_SIZE * TILE_SIZE
        val stitched = Bitmap.createBitmap(stitchedSize, stitchedSize, Bitmap.Config.ARGB_8888)
        val stitchCanvas = Canvas(stitched)

        data class TileResult(val row: Int, val col: Int, val bitmap: Bitmap?)
        val tileCoords = buildList {
            for (row in -1..1) {
                for (col in -1..1) {
                    val tileX = (centerX + col + tilesPerSide) % tilesPerSide
                    val tileY = (centerY + row).coerceIn(0, tilesPerSide - 1)
                    add(TileResult(row, col, null) to (tileX to tileY))
                }
            }
        }

        val tileResults = withTimeoutOrNull(MAP_TOTAL_TIMEOUT_MILLIS) {
            coroutineScope {
                tileCoords.map { (slot, xy) ->
                    async {
                        TileResult(slot.row, slot.col, tileFor(MAP_ZOOM, xy.first, xy.second, onOmit))
                    }
                }.awaitAll()
            }
        }

        if (tileResults == null) {
            stitched.recycle()
            Log.w(TAG, "Map omitted: timeout after ${MAP_TOTAL_TIMEOUT_MILLIS}ms")
            return null
        }

        for (result in tileResults) {
            val tile = result.bitmap
            if (tile == null) {
                stitched.recycle()
                val reason = omitReason.get() ?: "tile fetch failed"
                Log.w(TAG, "Map omitted: $reason")
                return null
            }
            stitchCanvas.drawBitmap(
                tile,
                (result.col + 1) * TILE_SIZE.toFloat(),
                (result.row + 1) * TILE_SIZE.toFloat(),
                null
            )
        }

        val cropLeft = (TILE_SIZE + offsetX - MAP_THUMBNAIL_SIZE / 2.0)
            .roundToInt()
            .coerceIn(0, stitched.width - MAP_THUMBNAIL_SIZE)
        val cropTop = (TILE_SIZE + offsetY - MAP_THUMBNAIL_SIZE / 2.0)
            .roundToInt()
            .coerceIn(0, stitched.height - MAP_THUMBNAIL_SIZE)

        val thumbnail = Bitmap.createBitmap(
            MAP_THUMBNAIL_SIZE,
            MAP_THUMBNAIL_SIZE,
            Bitmap.Config.ARGB_8888
        )
        val thumbnailCanvas = Canvas(thumbnail)
        thumbnailCanvas.drawBitmap(
            stitched,
            Rect(
                cropLeft,
                cropTop,
                cropLeft + MAP_THUMBNAIL_SIZE,
                cropTop + MAP_THUMBNAIL_SIZE
            ),
            Rect(0, 0, MAP_THUMBNAIL_SIZE, MAP_THUMBNAIL_SIZE),
            null
        )
        stitched.recycle()

        drawPin(thumbnailCanvas)
        drawAttribution(thumbnailCanvas)

        cacheMap(key, thumbnail)
        Log.i(
            TAG,
            "Map built: ${thumbnail.width}x${thumbnail.height} " +
                "from ${TILE_GRID_SIZE}x${TILE_GRID_SIZE} OSM tiles"
        )
        return thumbnail
    }

    private suspend fun tileFor(
        zoom: Int,
        x: Int,
        y: Int,
        onOmit: (String) -> Unit
    ): Bitmap? {
        val key = "$zoom/$x/$y"
        cachedTile(key)?.let { return it }
        val url = String.format(Locale.US, TILE_URL_FORMAT, zoom, x, y)

        for (attempt in 0 until TILE_RETRIES) {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = MAP_TIMEOUT_MILLIS
                connection.readTimeout = MAP_TIMEOUT_MILLIS
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", USER_AGENT)
                connection.setRequestProperty("Accept", "image/png,image/*;q=0.8,*/*;q=0.5")

                when (val status = connection.responseCode) {
                    in 200..299 -> {
                        val tile = connection.inputStream.use { BitmapFactory.decodeStream(it) }
                        if (tile != null) {
                            cacheTile(key, tile)
                            return tile
                        }
                        onOmit("decode fail")
                    }
                    else -> onOmit("HTTP status $status")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnknownHostException) {
                onOmit("no network (${e.javaClass.simpleName})")
            } catch (e: IOException) {
                onOmit("no network (${e.javaClass.simpleName})")
            } catch (e: Exception) {
                onOmit("decode fail (${e.javaClass.simpleName})")
            } finally {
                connection?.disconnect()
            }
            if (attempt < TILE_RETRIES - 1) {
                try {
                    delay(RETRY_DELAY_MILLIS)
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
        return null
    }

    @Synchronized
    private fun cachedTile(key: String): Bitmap? = tileCache.get(key)

    @Synchronized
    private fun cacheTile(key: String, bitmap: Bitmap) {
        tileCache.put(key, bitmap)
    }

    @Synchronized
    private fun cachedMap(key: String): Bitmap? = mapCache.get(key)

    @Synchronized
    private fun cacheMap(key: String, bitmap: Bitmap) {
        mapCache.put(key, bitmap)
    }

    private fun copyExif(exif: ExifInterface?, outputFile: File) {
        if (exif == null) return
        try {
            val outputExif = ExifInterface(outputFile.absolutePath)
            PRESERVED_EXIF_TAGS.forEach { tag ->
                exif.getAttribute(tag)?.let { value -> outputExif.setAttribute(tag, value) }
            }
            outputExif.setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL.toString()
            )
            outputExif.saveAttributes()
        } catch (e: Exception) {
            Log.w(TAG, "Could not preserve EXIF", e)
        }
    }

    private fun drawPin(canvas: Canvas) {
        val centerX = MAP_THUMBNAIL_SIZE / 2f
        val centerY = MAP_THUMBNAIL_SIZE / 2f
        val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(220, 40, 40) }
        canvas.drawCircle(centerX, centerY - 8f, 9f, pinPaint)
        val tail = Path().apply {
            moveTo(centerX - 6f, centerY - 2f)
            lineTo(centerX + 6f, centerY - 2f)
            lineTo(centerX, centerY + 12f)
            close()
        }
        canvas.drawPath(tail, pinPaint)
        canvas.drawCircle(
            centerX,
            centerY - 8f,
            3f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        )
    }

    private fun drawAttribution(canvas: Canvas) {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = ATTRIBUTION_TEXT_SIZE
        }
        val backdrop = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }
        val backdropTop = MAP_THUMBNAIL_SIZE - ATTRIBUTION_TEXT_SIZE - 6f
        canvas.drawRect(
            0f,
            backdropTop,
            MAP_THUMBNAIL_SIZE.toFloat(),
            MAP_THUMBNAIL_SIZE.toFloat(),
            backdrop
        )
        val text = "© OpenStreetMap contributors"
        val fitted = TextUtils.ellipsize(
            text,
            paint,
            MAP_THUMBNAIL_SIZE - 8f,
            TextUtils.TruncateAt.END
        ).toString()
        canvas.drawText(fitted, 4f, MAP_THUMBNAIL_SIZE - 6f, paint)
    }

    private fun ellipsize(text: String, paint: TextPaint, maxWidth: Float): String =
        TextUtils.ellipsize(text, paint, maxWidth, TextUtils.TruncateAt.END).toString()

    private fun Location.hasAccuracyCompat(): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            hasAccuracy()
        } else {
            @Suppress("DEPRECATION")
            accuracy > 0f
        }

    private companion object {
        const val TAG = "StampPhoto"
        const val JPEG_QUALITY = 92
        const val MAX_CACHED_MAPS = 16
        const val REFERENCE_MIN_DIMENSION = 1080f
        const val MIN_SCALE = 0.7f
        const val MAX_SCALE = 4f
        const val OUTER_MARGIN = 28f
        const val INNER_PADDING = 24f
        const val MAP_SIZE = 220f
        const val MAP_RADIUS = 18f
        const val LINE_GAP = 10f
        const val BLOCK_GAP = 14f
        const val CAPTION_GAP = 4f
        const val TITLE_TEXT_SIZE = 38f
        const val DETAIL_TEXT_SIZE = 28f
        const val ICON_GAP = 10f
        const val CARD_RADIUS = 22f
        const val CARD_ALPHA = 170
        const val CARD_BORDER_ALPHA = 55
        const val MAP_BORDER_ALPHA = 90
        const val LABEL_ALPHA = 190
        const val MAP_TIMEOUT_MILLIS = 4_000
        const val MAP_TOTAL_TIMEOUT_MILLIS = 6_000L
        const val USER_AGENT = "JetpackCameraGpsStamp/1.0"
        const val EXIF_DATE_FORMAT = "yyyy:MM:dd HH:mm:ss"
        const val DISPLAY_DATE_FORMAT = "MMM d, yyyy • h:mm a z"
        const val MAP_ZOOM = 16
        const val TILE_SIZE = 256
        const val TILE_GRID_SIZE = 3
        const val MAP_THUMBNAIL_SIZE = 300
        const val TILE_RETRIES = 2
        const val RETRY_DELAY_MILLIS = 120L
        const val MAX_CACHED_TILES = 48
        const val ATTRIBUTION_TEXT_SIZE = 14f
        const val TILE_URL_FORMAT = "https://tile.openstreetmap.org/%1\$d/%2\$d/%3\$d.png"
        val PRESERVED_EXIF_TAGS = listOf(
            "Make",
            "Model",
            "LensMake",
            "LensModel",
            "DateTime",
            "DateTimeOriginal",
            "DateTimeDigitized",
            "OffsetTimeOriginal",
            "OffsetTimeDigitized",
            "FNumber",
            "ExposureTime",
            "ISOSpeedRatings",
            "PhotographicSensitivity",
            "FocalLength",
            "FocalLengthIn35mmFilm",
            "Flash",
            "WhiteBalance",
            "GPSLatitudeRef",
            "GPSLatitude",
            "GPSLongitudeRef",
            "GPSLongitude",
            "GPSAltitudeRef",
            "GPSAltitude",
            "GPSTimeStamp",
            "GPSDateStamp",
            "GPSProcessingMethod",
            "GPSMapDatum",
            "GPSStatus",
            "GPSMeasureMode",
            "GPSSpeedRef",
            "GPSSpeed",
            "GPSTrackRef",
            "GPSTrack",
            "GPSImgDirectionRef",
            "GPSImgDirection"
        )
    }
}
