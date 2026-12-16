package com.alpine3d.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.webkit.*
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity(), LocationListener, SensorEventListener {

    private lateinit var webView: WebView
    private lateinit var tileEngine: OfflineTileEngine
    private lateinit var locationManager: LocationManager
    private lateinit var sensorManager: SensorManager

    private var accelerometerReading = FloatArray(3)
    private var magnetometerReading = FloatArray(3)
    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private var lastAzimuthSent = 0L

    private val openMapFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { handleImportedMapUri(it) }
    }

    private val openSasFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { handleImportedSasFolder(it) }
    }

    private val openLandmarkFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { handleImportedLandmarkUri(it) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tileEngine = OfflineTileEngine(this)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager

        webView = WebView(this)
        setContentView(webView)

        val assetLoader = WebViewAssetLoader.Builder()
            .setDomain("local.alpine3d")
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url ?: return null
                if (url.host == "local.alpine3d") {
                    val path = url.path ?: return null

                    // 1. Offline Raster Tiles: /tiles/{sourceId}/{z}/{x}/{y}
                    if (path.startsWith("/tiles/")) {
                        val parts = path.removePrefix("/tiles/").split("/")
                        if (parts.size >= 4) {
                            val sourceId = parts[0]
                            val z = parts[1].toIntOrNull() ?: return emptyTileResponse()
                            val x = parts[2].toIntOrNull() ?: return emptyTileResponse()
                            val yStr = parts[3].substringBefore(".")
                            val y = yStr.toIntOrNull() ?: return emptyTileResponse()

                            val result = tileEngine.getTileBytes(sourceId, z, x, y)
                            if (result != null) {
                                return WebResourceResponse(
                                    result.second,
                                    "UTF-8",
                                    200,
                                    "OK",
                                    mapOf("Access-Control-Allow-Origin" to "*"),
                                    ByteArrayInputStream(result.first)
                                )
                            }
                        }
                        return emptyTileResponse()
                    }

                    // 2. Offline SRTM .hgt 3D DEM Tiles: /dem/{z}/{x}/{y}.png
                    if (path.startsWith("/dem/")) {
                        val parts = path.removePrefix("/dem/").split("/")
                        if (parts.size >= 3) {
                            val z = parts[0].toIntOrNull() ?: return emptyTileResponse()
                            val x = parts[1].toIntOrNull() ?: return emptyTileResponse()
                            val y = parts[2].substringBefore(".").toIntOrNull() ?: return emptyTileResponse()
                            val bytes = tileEngine.getHgtTerrariumTile(z, x, y)
                            if (bytes != null) {
                                return WebResourceResponse(
                                    "image/png",
                                    "UTF-8",
                                    200,
                                    "OK",
                                    mapOf("Access-Control-Allow-Origin" to "*"),
                                    ByteArrayInputStream(bytes)
                                )
                            }
                        }
                        return emptyTileResponse()
                    }

                    // 3. Local Assets (/assets/www/...)
                    return assetLoader.shouldInterceptRequest(url)
                }
                return super.shouldInterceptRequest(view, request)
            }
        }

        webView.loadUrl("https://local.alpine3d/assets/www/index.html")
        requestRuntimePermissions()
    }

    private fun emptyTileResponse(): WebResourceResponse {
        return WebResourceResponse(
            "image/png",
            "UTF-8",
            204,
            "No Content",
            mapOf("Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1001)
        } else {
            startGpsUpdates()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            AlertDialog.Builder(this)
                .setTitle("صلاحية الوصول لملفات الخرائط")
                .setMessage("لقراءة كاش SAS.Planet وملفات MBTiles و SQLite و SRTM (.hgt) مباشرة من ذاكرة الهاتف بدون نسخ، يرجى منح التطبيق إذن الوصول إلى جميع الملفات.")
                .setPositiveButton("منح الإذن") { _, _ ->
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    } catch (_: Exception) {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
                .setNegativeButton("لاحقاً", null)
                .show()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            startGpsUpdates()
            tileEngine.scanDefaultDirectories()
            pushSourcesToWeb()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGpsUpdates() {
        try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1500L, 1f, this)
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000L, 5f, this)
                val lastKnown = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                lastKnown?.let { onLocationChanged(it) }
            }
        } catch (_: Exception) { }
    }

    override fun onLocationChanged(location: Location) {
        val js = "window.onNativeGpsUpdate && window.onNativeGpsUpdate(${location.latitude}, ${location.longitude}, ${location.altitude}, ${location.accuracy}, ${location.speed});"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    override fun onResume() {
        super.onResume()
        tileEngine.scanDefaultDirectories()
        pushSourcesToWeb()
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> System.arraycopy(event.values, 0, accelerometerReading, 0, 3)
            Sensor.TYPE_MAGNETIC_FIELD -> System.arraycopy(event.values, 0, magnetometerReading, 0, 3)
        }
        val now = System.currentTimeMillis()
        if (now - lastAzimuthSent > 120) {
            lastAzimuthSent = now
            if (SensorManager.getRotationMatrix(rotationMatrix, null, accelerometerReading, magnetometerReading)) {
                SensorManager.getOrientation(rotationMatrix, orientationAngles)
                val azimuthDeg = (Math.toDegrees(orientationAngles[0].toDouble()) + 360.0) % 360.0
                webView.evaluateJavascript("window.onNativeCompassUpdate && window.onNativeCompassUpdate($azimuthDeg);", null)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun handleImportedMapUri(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val fileName = getDisplayName(uri) ?: "offline_map.mbtiles"
            val lower = fileName.lowercase()

            // Resolve real file path if on primary external storage, otherwise copy to Alpine3D/maps
            val resolvedPath = resolveFilePathFromUri(uri)
            val targetFile = if (resolvedPath != null && File(resolvedPath).exists()) {
                File(resolvedPath)
            } else {
                val destDir = if (lower.endsWith(".hgt")) File(tileEngine.baseAppDir, "dem") else File(tileEngine.baseAppDir, "maps")
                val dest = File(destDir, fileName)
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dest).use { output -> input.copyTo(output) }
                }
                dest
            }

            if (lower.endsWith(".hgt")) {
                val ok = tileEngine.registerHgtFile(targetFile)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "تم تفعيل ملف الارتفاعات 3D: $fileName" else "اسم ملف HGT غير قياسي (مثال: N15E043.hgt)",
                        Toast.LENGTH_LONG
                    ).show()
                    webView.evaluateJavascript("window.onHgtDemLoaded && window.onHgtDemLoaded();", null)
                }
            } else {
                val type = if (lower.endsWith(".mbtiles")) "mbtiles" else "sqlitedb"
                val src = tileEngine.registerSqliteMap(targetFile.absolutePath, targetFile.nameWithoutExtension, type)
                withContext(Dispatchers.Main) {
                    if (src != null) {
                        Toast.makeText(this@MainActivity, "تم تحميل الخريطة: ${src.name}", Toast.LENGTH_SHORT).show()
                        pushSourcesToWeb()
                        webView.evaluateJavascript("window.activateNewOfflineLayer && window.activateNewOfflineLayer('${src.id}');", null)
                    } else {
                        Toast.makeText(this@MainActivity, "تعذر قراءة ملف قاعدة البيانات", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun handleImportedSasFolder(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) { }

        val docId = DocumentsContract.getTreeDocumentId(uri)
        val folderName = docId.substringAfterLast("/").substringAfterLast(":")
        val directPath = resolveTreeUriToPath(docId) ?: ""

        val src = tileEngine.registerSasFolder(directPath, "SAS: $folderName", uri.toString())
        Toast.makeText(this, "تم ربط مجلد كاش SAS.Planet: $folderName", Toast.LENGTH_SHORT).show()
        pushSourcesToWeb()
        webView.evaluateJavascript("window.activateNewOfflineLayer && window.activateNewOfflineLayer('${src.id}');", null)
    }

    private fun handleImportedLandmarkUri(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val fileName = getDisplayName(uri) ?: "layer.kml"
            val geoJson = contentResolver.openInputStream(uri)?.use {
                KmlKmzParser.parseToGeoJson(it, fileName)
            } ?: return@launch

            withContext(Dispatchers.Main) {
                val escaped = JSONObject.quote(geoJson)
                val nameEsc = JSONObject.quote(fileName)
                webView.evaluateJavascript("window.onGeoJsonImported && window.onGeoJsonImported($nameEsc, $escaped);", null)
                Toast.makeText(this@MainActivity, "تم استيراد الطبقة: $fileName", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun resolveFilePathFromUri(uri: Uri): String? {
        if ("file".equals(uri.scheme, ignoreCase = true)) return uri.path
        if (DocumentsContract.isDocumentUri(this, uri)) {
            val docId = DocumentsContract.getDocumentId(uri)
            if (uri.authority == "com.android.externalstorage.documents") {
                val split = docId.split(":")
                if (split.size >= 2 && split[0].equals("primary", true)) {
                    return "${Environment.getExternalStorageDirectory()}/${split[1]}"
                }
            }
        }
        return null
    }

    private fun resolveTreeUriToPath(docId: String): String? {
        val split = docId.split(":")
        if (split.size >= 2 && split[0].equals("primary", true)) {
            return "${Environment.getExternalStorageDirectory()}/${split[1]}"
        }
        return null
    }

    private fun getDisplayName(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx)
        }
        return uri.lastPathSegment
    }

    private fun pushSourcesToWeb() {
        val json = tileEngine.getSourcesJson()
        val hasHgt = tileEngine.hasDemData()
        webView.post {
            webView.evaluateJavascript("window.onOfflineSourcesUpdated && window.onOfflineSourcesUpdated($json, $hasHgt);", null)
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun requestInitialData() {
            tileEngine.scanDefaultDirectories()
            pushSourcesToWeb()
        }

        @JavascriptInterface
        fun pickMapFile() {
            runOnUiThread {
                openMapFileLauncher.launch(arrayOf("*/*"))
            }
        }

        @JavascriptInterface
        fun pickSasFolder() {
            runOnUiThread {
                openSasFolderLauncher.launch(null)
            }
        }

        @JavascriptInterface
        fun pickLandmarkFile() {
            runOnUiThread {
                openLandmarkFileLauncher.launch(arrayOf("*/*"))
            }
        }

        @JavascriptInterface
        fun removeOfflineSource(id: String) {
            tileEngine.removeSource(id)
            pushSourcesToWeb()
        }

        @JavascriptInterface
        fun getElevationAt(lat: Double, lon: Double): Double {
            return tileEngine.sampleHgtElevation(lat, lon) ?: Double.NaN
        }

        @JavascriptInterface
        fun copyText(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Coordinates", text))
                Toast.makeText(this@MainActivity, "تم نسخ الإحداثيات: $text", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun saveGeoJsonToDisk(fileName: String, content: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                val outFile = File(File(tileEngine.baseAppDir, "landmarks"), fileName)
                outFile.writeText(content, Charsets.UTF_8)
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "تم الحفظ في: ${outFile.absolutePath}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
