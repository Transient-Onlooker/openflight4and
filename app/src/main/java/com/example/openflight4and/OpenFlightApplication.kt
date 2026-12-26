package com.example.openflight4and

import android.app.Application
import com.example.openflight4and.data.AirportRepository
import com.google.android.gms.ads.MobileAds

class OpenFlightApplication : Application() {
    val airportRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AirportRepository(this) { message, error ->
            android.util.Log.e("AppRepository", message, error)
        }
    }

    override fun onCreate() {
        super.onCreate()
        airportRepository
        MobileAds.initialize(this)
    }
}
