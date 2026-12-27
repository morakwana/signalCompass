package com.example.signalcompass

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.TelephonyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

data class SignalSnapshot(
    val source: String = "None",
    val signalDbm: Int = -120,
    val pingMs: Long = 0,
    val jitterMs: Double = 0.0,
    val downloadMbps: Double? = null,
    val qualityScore: Double = 0.0,
    val bearingToBest: Float? = null,
    val trackingMode: String = "GPS"
)

data class LocalPoint(val xMeters: Double, val yMeters: Double, val score: Double)
data class GpsBreadcrumb(val location: Location, val score: Double)

class SignalEngine(private val context: Context) {

    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val telephonyManager =
        context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val pingHistory = mutableListOf<Long>()
    private val gpsBreadcrumbs = mutableListOf<GpsBreadcrumb>()

    // Indoor dead-reckoning state (meters relative to start)
    private var indoorX = 0.0
    private var indoorY = 0.0
    private var lastStepCount: Float? = null
    private val indoorPoints = mutableListOf<LocalPoint>()

    @SuppressLint("MissingPermission")
    fun readSignalStrength(): Pair<String, Int> {
        val network = connectivityManager.activeNetwork
        val caps = connectivityManager.getNetworkCapabilities(network)

        return when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> {
                @Suppress("DEPRECATION")
                val rssi = wifiManager.connectionInfo?.rssi ?: -120
                "Wi-Fi" to rssi
            }
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> {
                var dbm = -120
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val cellInfoList = telephonyManager.allCellInfo.orEmpty()
                    for (info in cellInfoList) {
                        if (info.isRegistered) {
                            dbm = when (val strength = info.cellSignalStrength) {
                                is CellSignalStrengthNr -> strength.ssRsrp
                                is CellSignalStrengthLte -> strength.rsrp
                                else -> strength.dbm
                            }
                            break
                        }
                    }
                }
                "Cellular" to dbm
            }
            else -> "Offline" to -120
        }
    }

    suspend fun measurePingAndJitter(
        host: String = "1.1.1.1",
        port: Int = 53
    ): Pair<Long, Double> = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        val ping = try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 1500)
            }
            (System.nanoTime() - start) / 1_000_000
        } catch (_: Exception) {
            1500L
        }

        pingHistory.add(ping)
        if (pingHistory.size > 6) pingHistory.removeAt(0)

        var jitter = 0.0
        if (pingHistory.size > 1) {
            var diffSum = 0.0
            for (i in 1 until pingHistory.size) {
                diffSum += abs(pingHistory[i] - pingHistory[i - 1])
            }
            jitter = diffSum / (pingHistory.size - 1)
        }
        ping to jitter
    }

    suspend fun measureDownloadMbps(bytes: Int = 2_000_000): Double =
        withContext(Dispatchers.IO) {
            val url = URL("https://speed.cloudflare.com/__down?bytes=$bytes")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 8000
            }
            try {
                val start = System.nanoTime()
                val totalBytes = conn.inputStream.use { input ->
                    val buf = ByteArray(16 * 1024)
                    var readTotal = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        readTotal += n
                    }
                    readTotal
                }
                val seconds = (System.nanoTime() - start) / 1_000_000_000.0
                if (seconds <= 0.0 || totalBytes == 0) 0.0
                else (totalBytes * 8.0) / (seconds * 1_000_000.0)
            } catch (_: Exception) {
                0.0
            } finally {
                conn.disconnect()
            }
        }

    fun calculateScore(
        dbm: Int,
        ping: Long,
        jitter: Double,
        downloadMbps: Double?
    ): Double {
        val signalNorm = ((dbm + 120).coerceIn(0, 75) / 75.0) * 100.0
        val pingPenalty = (ping / 10.0).coerceIn(0.0, 35.0)
        val jitterPenalty = (jitter / 5.0).coerceIn(0.0, 15.0)
        val speedBonus = downloadMbps?.let { (it / 100.0 * 15.0).coerceIn(0.0, 15.0) } ?: 0.0
        return (signalNorm + speedBonus - pingPenalty - jitterPenalty).coerceIn(0.0, 100.0)
    }

    fun updateStepCounter(totalSteps: Float, azimuthDeg: Float) {
        val prev = lastStepCount
        lastStepCount = totalSteps
        if (prev == null || totalSteps < prev) return

        val deltaSteps = totalSteps - prev
        if (deltaSteps <= 0f) return

        val stepLengthMeters = 0.72
        val dist = deltaSteps * stepLengthMeters
        val rad = Math.toRadians(azimuthDeg.toDouble())
        indoorX += sin(rad) * dist
        indoorY += cos(rad) * dist
    }

    fun recordAndGetBearing(
        currentLocation: Location?,
        azimuthDeg: Float,
        score: Double,
        preferIndoor: Boolean
    ): Pair<Float?, String> {
        if (!preferIndoor && currentLocation != null && currentLocation.accuracy <= 25f) {
            val last = gpsBreadcrumbs.lastOrNull()
            if (last == null || last.location.distanceTo(currentLocation) >= 2f) {
                gpsBreadcrumbs.add(GpsBreadcrumb(Location(currentLocation), score))
                if (gpsBreadcrumbs.size > 150) gpsBreadcrumbs.removeAt(0)
            }
            val best = gpsBreadcrumbs.maxByOrNull { it.score } ?: return null to "GPS"
            if (currentLocation.distanceTo(best.location) < 1.5f) return null to "GPS"
            return currentLocation.bearingTo(best.location) to "GPS"
        }

        // Indoor step-counter dead reckoning fallback
        val lastLocal = indoorPoints.lastOrNull()
        val moved = lastLocal?.let {
            kotlin.math.hypot(indoorX - it.xMeters, indoorY - it.yMeters)
        } ?: Double.MAX_VALUE

        if (moved >= 1.5) {
            indoorPoints.add(LocalPoint(indoorX, indoorY, score))
            if (indoorPoints.size > 150) indoorPoints.removeAt(0)
        }

        val bestLocal = indoorPoints.maxByOrNull { it.score } ?: return null to "Indoor Steps"
        val dx = bestLocal.xMeters - indoorX
        val dy = bestLocal.yMeters - indoorY
        if (kotlin.math.hypot(dx, dy) < 1.2) return null to "Indoor Steps"

        val bearingDeg = ((Math.toDegrees(atan2(dx, dy)) + 360.0) % 360.0).toFloat()
        return bearingDeg to "Indoor Steps"
    }
}
