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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * Adds a small informational card to the bottom of saved photos when "Stamp photo" is enabled.
 *
 * Every failure is best effort: a missing fix, address, or map simply omits that line. The
 * original EXIF (especially GPS metadata) is copied to the re-encoded image.
 */
@Singleton
class StampPhotoImagePostProcessor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val locationResolver: StampPhotoLocationResolver,
    @IODispatcher private val ioContext: CoroutineDispatcher
) : ImagePostProcessor {
    private val mapCache = object : LruCache<String, Bitmap>(MAX_CACHED_MAPS) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / BYTES_PER_KB
    }

    override suspend fun postProcessImage(uri: Uri) {
        if (!settingsRepository.getCurrentDefaultCameraAppSettings().stampPhotoEnabled) return
        withContext(ioContext) {
            try {
                stamp(uri)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                // Stamping is decoration, never a reason to fail a capture.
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

        val bitmap = BitmapFactory.decodeByteArray(originalBytes, 0, originalBytes.size)
            ?: return
        val orientation = originalExif?.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        ) ?: ExifInterface.ORIENTATION_NORMAL
        val upright = rotateForExif(bitmap, orientation)
        val working = upright.copy(Bitmap.Config.ARGB_8888, true)

        val location = locationResolver.currentLocation()
        val latLon = location?.let { it.latitude to it.longitude }
            ?: originalExif?.latLongOrNull()
        val address = latLon?.let { (lat, lon) -> addressFor(lat, lon) }
        val map = latLon?.let { (lat, lon) -> mapFor(lat, lon) }

        drawCard(working, originalExif, location, latLon, address, map)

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
        if (latLong[0] == 0f && latLong[1] == 0f) return null
        return latLong[0].toDouble() to latLong[1].toDouble()
    }

    private fun drawCard(
        bitmap: Bitmap,
        exif: ExifInterface?,
        location: Location?,
        latLon: Pair<Double, Double>?,
        address: String?,
        map: Bitmap?
    ) {
        val canvas = Canvas(bitmap)
        val width = bitmap.width
        val height = bitmap.height
        val scale = (width / REFERENCE_WIDTH).coerceIn(MIN_SCALE, MAX_SCALE)
        val padding = (BASE_PADDING * scale).toInt()
            .coerceAtMost(width / 8)
            .coerceAtMost(height / 8)
        val cardHeight = (BASE_CARD_HEIGHT * scale).coerceAtMost(height * MAX_CARD_HEIGHT_FRACTION)
        val cardTop = height - cardHeight
        val inset = padding

        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(CARD_ALPHA, 0, 0, 0)
        }
        canvas.drawRoundRect(
            RectF(
                inset.toFloat(),
                cardTop,
                (width - inset).toFloat(),
                (height - inset).toFloat()
            ),
            CARD_RADIUS * scale,
            CARD_RADIUS * scale,
            cardPaint
        )

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = BASE_TEXT_SIZE * scale
            typeface = Typeface.DEFAULT_BOLD
            isFakeBoldText = true
        }
        val detailPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(DETAIL_ALPHA, 255, 255, 255)
            textSize = BASE_DETAIL_SIZE * scale
        }

        var textX = padding * 2
        if (map != null) {
            val targetHeight = cardHeight - padding * 2
            val targetWidth = targetHeight * MAP_ASPECT_RATIO
            val mapRect = Rect(
                padding * 2,
                (cardTop + (cardHeight - targetHeight) / 2).toInt(),
                (padding * 2 + targetWidth).toInt(),
                (cardTop + (cardHeight + targetHeight) / 2).toInt()
            )
            canvas.drawBitmap(map, null, mapRect, cardPaint)
            textX = mapRect.right + padding
        }

        val availableWidth = (width - padding - textX).toFloat()
        var y = cardTop + padding + BASE_TEXT_SIZE * scale

        val timestamp = exif?.let(::timestampFromExif) ?: formattedNow()
        canvas.drawText(
            ellipsize(timestamp, textPaint, availableWidth),
            textX.toFloat(),
            y,
            textPaint
        )
        y += LINE_SPACING * scale

        val coordinate = if (latLon == null) {
            "Location unavailable"
        } else {
            buildString {
                append(String.format(Locale.US, "%.6f, %.6f", latLon.first, latLon.second))
                if (location?.hasAltitude() == true) {
                    append(String.format(Locale.US, "  •  %.0f m", location.altitude))
                } else {
                    val altitude = exif?.getAltitude(Double.NaN)
                    if (altitude != null && !altitude.isNaN()) {
                        append(String.format(Locale.US, "  •  %.0f m", altitude))
                    }
                }
            }
        }
        canvas.drawText(
            ellipsize(coordinate, detailPaint, availableWidth),
            textX.toFloat(),
            y,
            detailPaint
        )

        if (!address.isNullOrEmpty()) {
            y += LINE_SPACING * scale
            canvas.drawText(
                ellipsize(address, detailPaint, availableWidth),
                textX.toFloat(),
                y,
                detailPaint
            )
        }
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
    private fun addressFor(lat: Double, lon: Double): String? = try {
        val geocoder = Geocoder(context, Locale.getDefault())
        val addresses: List<Address>? = geocoder.getFromLocation(lat, lon, 1)
        addresses?.firstOrNull()?.getAddressLine(0)?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    private fun mapFor(lat: Double, lon: Double): Bitmap? {
        val key = String.format(Locale.US, "%.5f,%.5f", lat, lon)
        cachedMap(key)?.let { return it }
        val url = String.format(
            Locale.US,
            MAP_URL_FORMAT,
            lat,
            lon,
            lat,
            lon
        )
        val bitmap = try {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = MAP_TIMEOUT_MILLIS
            connection.readTimeout = MAP_TIMEOUT_MILLIS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.inputStream.use { BitmapFactory.decodeStream(it) }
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

    private companion object {
        const val TAG = "StampPhotoProcessor"
        const val JPEG_QUALITY = 92
        const val MAX_CACHED_MAPS = 16
        const val BYTES_PER_KB = 1024
        const val REFERENCE_WIDTH = 1000f
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 4f
        const val BASE_PADDING = 24f
        const val BASE_CARD_HEIGHT = 200f
        const val MAX_CARD_HEIGHT_FRACTION = 0.35f
        const val BASE_TEXT_SIZE = 34f
        const val BASE_DETAIL_SIZE = 28f
        const val LINE_SPACING = 52f
        const val CARD_RADIUS = 24f
        const val CARD_ALPHA = 210
        const val DETAIL_ALPHA = 235
        const val MAP_ASPECT_RATIO = 240f / 140f
        const val MAP_TIMEOUT_MILLIS = 4_000
        const val USER_AGENT = "JetpackCameraGpsStamp/1.0"
        const val EXIF_DATE_FORMAT = "yyyy:MM:dd HH:mm:ss"
        const val DISPLAY_DATE_FORMAT = "MMM d, yyyy  h:mm a"
        const val MAP_URL_FORMAT =
            "https://staticmap.openstreetmap.de/staticmap.php" +
                "?center=%1\$f,%2\$f&zoom=16&size=240x140&markers=%3\$f,%4\$f,red-pushpin"
        val PRESERVED_EXIF_TAGS = listOf(
            "Make",
            "Model",
            "LensMake",
            "LensModel",
            "DateTime",
            "DateTimeOriginal",
            "DateTimeDigitized",
            "FNumber",
            "ExposureTime",
            "ISOSpeedRatings",
            "FocalLength",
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
