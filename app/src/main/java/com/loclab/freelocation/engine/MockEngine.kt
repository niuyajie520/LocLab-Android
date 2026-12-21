package com.loclab.freelocation.engine

import android.content.Context
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.RunMode

sealed class EngineResult {
    data object Ok : EngineResult()
    data class Error(val code: String, val message: String) : EngineResult()
}

interface MockEngine {
    val mode: RunMode
    fun isMockLocationAvailable(context: Context): Boolean
    fun startLocationMock(context: Context, initial: MockLocationItem): EngineResult
    fun updateLocation(item: MockLocationItem, speedMps: Float = 0f, bearingDeg: Float = 0f): EngineResult
    fun updateLocationImmediate(item: MockLocationItem, speedMps: Float = 0f, bearingDeg: Float = 0f): EngineResult =
        updateLocation(item, speedMps, bearingDeg)
    fun stopLocationMock(): EngineResult
    fun startWifiMock(context: Context, wifi: MockWifiItem): EngineResult
    fun stopWifiMock(context: Context): EngineResult
    fun updateTargetedPackages(context: Context, packages: List<String>): EngineResult
}
