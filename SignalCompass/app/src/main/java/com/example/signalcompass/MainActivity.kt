package com.example.signalcompass

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity(), SensorEventListener, LocationListener {

    private lateinit var signalEngine: SignalEngine
    private lateinit var sensorManager: SensorManager
    private lateinit var locationManager: LocationManager

    private var currentAzimuth by mutableFloatStateOf(0f)
    private var currentLocation: Location? = null
    private var latestStepTotal: Float? = null

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { startLocationUpdates() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        signalEngine = SignalEngine(this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager

        val perms = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.READ_PHONE_STATE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(Manifest.permission.ACTIVITY_RECOGNITION)
            }
        }.toTypedArray()
        requestPermissions.launch(perms)

        setContent {
            var snapshot by remember { mutableStateOf(SignalSnapshot()) }
            var lastSpeedMbps by remember { mutableStateOf<Double?>(null) }
            var testingSpeed by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()

            LaunchedEffect(Unit) {
                while (true) {
                    val (source, dbm) = signalEngine.readSignalStrength()
                    val (ping, jitter) = signalEngine.measurePingAndJitter()
                    val score = signalEngine.calculateScore(dbm, ping, jitter, lastSpeedMbps)
                    val preferIndoor = source == "Wi-Fi"
                    val (bearing, mode) = signalEngine.recordAndGetBearing(
                        currentLocation = currentLocation,
                        azimuthDeg = currentAzimuth,
                        score = score,
                        preferIndoor = preferIndoor
                    )

                    snapshot = SignalSnapshot(
                        source = source,
                        signalDbm = dbm,
                        pingMs = ping,
                        jitterMs = jitter,
                        downloadMbps = lastSpeedMbps,
                        qualityScore = score,
                        bearingToBest = bearing,
                        trackingMode = mode
                    )
                    delay(1000)
                }
            }

            SignalCompassScreen(
                snapshot = snapshot,
                deviceAzimuth = currentAzimuth,
                testingSpeed = testingSpeed,
                onRunSpeedTest = {
                    if (!testingSpeed) {
                        testingSpeed = true
                        scope.launch {
                            lastSpeedMbps = signalEngine.measureDownloadMbps()
                            testingSpeed = false
                        }
                    }
                }
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        val hasFine = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (hasFine) {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 1f, this)
            locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 1f, this)
        }
    }

    override fun onResume() {
        super.onResume()
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.also {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)?.also {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        startLocationUpdates()
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
        locationManager.removeUpdates(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        when (event?.sensor?.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                val rot = FloatArray(9)
                SensorManager.getRotationMatrixFromVector(rot, event.values)
                val orientation = FloatArray(3)
                SensorManager.getOrientation(rot, orientation)
                currentAzimuth = ((Math.toDegrees(orientation[0].toDouble()) + 360.0) % 360.0).toFloat()
            }
            Sensor.TYPE_STEP_COUNTER -> {
                val steps = event.values.firstOrNull() ?: return
                latestStepTotal = steps
                signalEngine.updateStepCounter(steps, currentAzimuth)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    override fun onLocationChanged(location: Location) { currentLocation = location }
}

@Composable
fun SignalCompassScreen(
    snapshot: SignalSnapshot,
    deviceAzimuth: Float,
    testingSpeed: Boolean,
    onRunSpeedTest: () -> Unit
) {
    val targetRotation = snapshot.bearingToBest?.let { (it - deviceAzimuth + 360f) % 360f }

    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF121212)) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("LIVE RF COMPASS", color = Color.Gray, fontSize = 14.sp, letterSpacing = 2.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    "${snapshot.source} • ${snapshot.trackingMode}",
                    color = Color(0xFF90CAF9), fontSize = 15.sp
                )
                Text(
                    "Score: ${"%.0f".format(snapshot.qualityScore)}/100",
                    color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold
                )
            }

            Box(modifier = Modifier.size(220.dp), contentAlignment = Alignment.Center) {
                if (targetRotation != null) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        rotate(targetRotation) {
                            val path = Path().apply {
                                moveTo(size.width / 2f, 20f)
                                lineTo(size.width / 2f + 45f, size.height - 60f)
                                lineTo(size.width / 2f, size.height - 95f)
                                lineTo(size.width / 2f - 45f, size.height - 60f)
                                close()
                            }
                            drawPath(path, color = Color(0xFF00E676))
                        }
                    }
                } else {
                    Text(
                        "Walk around to map\nbetter signal",
                        color = Color.LightGray,
                        fontSize = 16.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    MetricBox("SIGNAL", "${snapshot.signalDbm} dBm")
                    MetricBox("PING", "${snapshot.pingMs} ms")
                    MetricBox("JITTER", "${"%.1f".format(snapshot.jitterMs)} ms")
                    MetricBox(
                        "SPEED",
                        snapshot.downloadMbps?.let { "${"%.1f".format(it)} Mb" } ?: "--"
                    )
                }
                Spacer(Modifier.height(20.dp))
                Button(onClick = onRunSpeedTest, enabled = !testingSpeed) {
                    Text(if (testingSpeed) "Testing Speed..." else "Run Speed Test")
                }
            }
        }
    }
}

@Composable
fun MetricBox(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = Color.Gray, fontSize = 11.sp)
        Text(value, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }
}
