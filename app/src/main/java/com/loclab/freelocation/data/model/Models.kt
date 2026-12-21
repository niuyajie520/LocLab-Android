package com.loclab.freelocation.data.model

enum class RunMode(val prefValue: String) {
    NOROOT("noroot"),
    ROOT("root");

    companion object {
        fun fromPref(value: String?): RunMode? = when (value) {
            "noroot" -> NOROOT
            "root" -> ROOT
            else -> null
        }
    }
}

data class MockLocationItem(
    val id: Long = 0L,
    val name: String,
    val address: String = "",
    val city: String = "",
    val country: String = "",
    val latitude: Double,
    val longitude: Double,
    val altitude: Double = 0.0,
    val accuracy: Float = 1.2f,
    val pinned: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun formatLatLng(): String = "${trimCoord(latitude)},${trimCoord(longitude)}"

    fun subtitle(): String {
        val parts = listOf(city, country).filter { it.isNotBlank() }
        return if (parts.isNotEmpty()) parts.joinToString(" • ") else address
    }

    companion object {
        fun trimCoord(v: Double): String {
            val s = "%.6f".format(java.util.Locale.US, v)
            return s.trimEnd('0').trimEnd('.')
        }
    }
}

data class RoutePoint(
    val latitude: Double,
    val longitude: Double,
    val altitude: Double = 0.0,
    /** 相对路线基准速度的倍数，飞行路线用它表示起飞/巡航/降落的速度变化；普通路线恒为 1。 */
    val speedFactor: Float = 1f
)

data class MockRouteItem(
    val id: Long = 0L,
    val name: String,
    val startName: String,
    val startLat: Double,
    val startLng: Double,
    val endName: String,
    val endLat: Double,
    val endLng: Double,
    val waypoints: List<RoutePoint> = emptyList(),
    val speedMps: Float = 5.0f,
    val repeat: Boolean = false,
    val pinned: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
) {
    fun allPoints(): List<RoutePoint> {
        if (waypoints.size >= 2) return waypoints
        return listOf(RoutePoint(startLat, startLng), RoutePoint(endLat, endLng))
    }
}

data class MockWifiItem(
    val id: Long = 0L,
    val ssid: String,
    val bssid: String,
    val frequency: Int = 2437,
    val level: Int = -55,
    val capabilities: String = "[WPA2-PSK-CCMP][ESS]",
    val pinned: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)

data class TargetAppItem(
    val packageName: String,
    val appName: String,
    val selected: Boolean = true
)

data class EngineSnapshot(
    val isMockingLocation: Boolean = false,
    val isMockingRoute: Boolean = false,
    val isRoutePaused: Boolean = false,
    val isMockingWifi: Boolean = false,
    val activeMode: RunMode = RunMode.NOROOT,
    val currentLocation: MockLocationItem? = null,
    val activeRouteName: String? = null,
    val routeDistanceMeters: Double = 0.0,
    val routeTotalMeters: Double = 0.0,
    val routeProgress: Float = 0f,
    val routeSpeedMps: Float = 0f,
    val simulatedSteps: Long = 0L,
    val joystickActive: Boolean = false,
    val cellsMockEnabled: Boolean = false,
    val targetedPackagesCount: Int = 0,
    val rootStatusSummary: String = "Unknown",
    val lastError: String? = null
) {
    val isAnyMocking: Boolean get() = isMockingLocation || isMockingRoute
}
