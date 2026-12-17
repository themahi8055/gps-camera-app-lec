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
import java.text.SimpleDateFormat
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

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
    private val locationResolver: StampPhotoLocationResolver,
    @IODispatcher private val ioContext: CoroutineDispatcher
) : ImagePostProcessor {
    private val mapCache = object : LruCache<String, Bitmap>(MAX_CACHED_MAPS) {}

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

        val timestamp = exif?.let(::timestampFromExif) ?: formattedNow()
        val detailLines = buildList {
            if (latLon != null) {
                val coords = String.format(
                    Locale.US,
                    "%.5f, %.5f",
                    latLon.first,
                    latLon.second
                )
                add(StampLine("GPS", coords))
                buildAccuracyAltitude(location, exif)?.let { add(StampLine("Details", it)) }
                if (!address.isNullOrBlank()) add(StampLine("Address", address.trim()))
            }
        }

        val hasMap = map != null
        val textLeftBase = margin + innerPad + if (hasMap) (mapSize + innerPad) else 0f
        val textRight = width - margin - innerPad
        val textWidth = (textRight - textLeftBase).coerceAtLeast(minDim * 0.25f)

        val capturedLabel = "CAPTURED"
        val capturedLabelHeight = labelPaint.fontMetrics.run { descent - ascent }
        val titleHeight = titlePaint.fontMetrics.run { descent - ascent }
        val detailHeight = valuePaint.fontMetrics.run { descent - ascent }
        val captionGap = CAPTION_GAP * scale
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
        }

        val textTop = cardRect.top + (cardRect.height() - textBlockHeight) / 2f
        val capturedBaseline = textTop - labelPaint.fontMetrics.ascent
        canvas.drawText(capturedLabel, textLeftBase, capturedBaseline, labelPaint)

        val titleTop = textTop + capturedLabelHeight + captionGap
        var y = titleTop - titlePaint.fontMetrics.ascent
        canvas.drawText(
            ellipsize(timestamp, titlePaint, textWidth),
            textLeftBase,
            y,
            titlePaint
        )

        detailLines.forEachIndexed { index, line ->
            y += (if (index == 0) blockGap else lineGap) + detailHeight
            val label = "${line.label}  "
            val labelWidth = labelPaint.measureText(label)
            val valueX = textLeftBase + labelWidth
            val available = (textRight - valueX).coerceAtLeast(24f * scale)
            canvas.drawText(label, textLeftBase, y, labelPaint)
            canvas.drawText(ellipsize(line.value, valuePaint, available), valueX, y, valuePaint)
        }
    }

    private data class StampLine(val label: String, val value: String)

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

    private fun mapFor(lat: Double, lon: Double): Bitmap? {
        val key = String.format(Locale.US, "%.5f,%.5f", lat, lon)
        cachedMap(key)?.let { return it }
        val url = String.format(Locale.US, MAP_URL_FORMAT, lat, lon, lat, lon)
        val bitmap = try {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = MAP_TIMEOUT_MILLIS
            connection.readTimeout = MAP_TIMEOUT_MILLIS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "image/png,image/*;q=0.8,*/*;q=0.5")
            try {
                if (connection.responseCode !in 200..299) return null
                connection.inputStream.use { BitmapFactory.decodeStream(it) }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            null
        }
        return bitmap?.also { cacheMap(key, it) }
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
        const val TAG = "StampPhotoProcessor"
        const val JPEG_QUALITY = 92
        const val MAX_CACHED_MAPS = 16
        const val REFERENCE_MIN_DIMENSION = 1080f
        const val MIN_SCALE = 0.7f
        const val MAX_SCALE = 4f
        const val OUTER_MARGIN = 28f
        const val INNER_PADDING = 24f
        const val MAP_SIZE = 170f
        const val MAP_RADIUS = 16f
        const val LINE_GAP = 10f
        const val BLOCK_GAP = 14f
        const val CAPTION_GAP = 3f
        const val TITLE_TEXT_SIZE = 34f
        const val DETAIL_TEXT_SIZE = 24f
        const val CARD_RADIUS = 22f
        const val CARD_ALPHA = 170
        const val CARD_BORDER_ALPHA = 55
        const val MAP_BORDER_ALPHA = 90
        const val LABEL_ALPHA = 190
        const val MAP_TIMEOUT_MILLIS = 4_000
        const val USER_AGENT = "JetpackCameraGpsStamp/1.0"
        const val EXIF_DATE_FORMAT = "yyyy:MM:dd HH:mm:ss"
        const val DISPLAY_DATE_FORMAT = "MMM d, yyyy • h:mm a z"
        const val MAP_URL_FORMAT =
            "https://staticmap.openstreetmap.de/staticmap.php" +
                "?center=%1$.5f,%2$.5f&zoom=16&size=240x240&markers=%3$.5f,%4$.5f,red-pushpin"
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
