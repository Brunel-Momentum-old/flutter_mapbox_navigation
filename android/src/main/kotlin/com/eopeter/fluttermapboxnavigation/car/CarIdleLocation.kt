package com.eopeter.fluttermapboxnavigation.car

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.mapbox.android.core.location.LocationEngineCallback
import com.mapbox.android.core.location.LocationEngineProvider
import com.mapbox.android.core.location.LocationEngineRequest
import com.mapbox.android.core.location.LocationEngineResult

/**
 * Where the driver is while no trip says so. The phone's own position: it
 * never starts a Mapbox trip or free-drive session.
 */
internal class CarIdleLocation(context: Context, private val onFix: (Location) -> Unit) {
    private val context = context.applicationContext
    private val engine = LocationEngineProvider.getBestLocationEngine(this.context)
    private var isOn = false

    private val fixes = object : LocationEngineCallback<LocationEngineResult> {
        override fun onSuccess(result: LocationEngineResult) {
            if (isOn) result.lastLocation?.let(onFix)
        }

        override fun onFailure(exception: Exception) = Unit
    }

    /** Asked again while it is wanted: the driver may allow it meanwhile. */
    @SuppressLint("MissingPermission")
    fun set(on: Boolean) {
        if (on == isOn || (on && !allowed())) return
        isOn = on
        try {
            if (on) {
                engine.getLastLocation(fixes)
                engine.requestLocationUpdates(
                    LocationEngineRequest.Builder(INTERVAL_MS)
                        .setPriority(LocationEngineRequest.PRIORITY_HIGH_ACCURACY)
                        .setDisplacement(10f)
                        .build(),
                    fixes, Looper.getMainLooper(),
                )
            } else {
                engine.removeLocationUpdates(fixes)
            }
        } catch (e: Exception) {
            Log.w("CarIdleLocation", "no position: $e")
        }
    }

    private fun allowed() =
        listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    private companion object {
        const val INTERVAL_MS = 3000L
    }
}
