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

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.jetpackcamera.core.location.LocationProvider
import com.google.jetpackcamera.di.IODispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Resolves a best-effort location for photo stamping.
 *
 * Google Play Services' fused provider is preferred when it is installed. Devices without Play
 * Services fall back to the app's platform [LocationProvider]. All failures are treated as a
 * missing location so stamping never fails a capture.
 */
@Singleton
class StampPhotoLocationResolver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val platformLocationProvider: Optional<LocationProvider>,
    @IODispatcher private val ioContext: CoroutineDispatcher
) {
    suspend fun currentLocation(): Location? = withContext(ioContext) {
        if (!hasLocationPermission()) return@withContext null
        val platformLocation = if (platformLocationProvider.isPresent) {
            platformLocationProvider.get().currentLocationOrNull()
        } else {
            null
        }
        fusedLocation() ?: platformLocation
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    private suspend fun fusedLocation(): Location? {
        if (GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(context) != ConnectionResult.SUCCESS
        ) {
            return null
        }
        return try {
            val client: FusedLocationProviderClient =
                LocationServices.getFusedLocationProviderClient(context)
            withTimeout(FUSED_LOCATION_TIMEOUT_MILLIS) {
                client.getCurrentLocation(Priority.PRIORITY_LOW_POWER, null).await()
                    ?: client.lastLocation.await()
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
    }

    private fun LocationProvider.currentLocationOrNull(): Location? = try {
        getCurrentLocation()
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val FUSED_LOCATION_TIMEOUT_MILLIS = 3_000L
    }
}
