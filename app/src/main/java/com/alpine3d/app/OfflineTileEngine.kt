package com.alpine3d.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.*

data class OfflineLayerSource(
    val id: String,
    val name: String,
    val type: String, // "mbtiles", "sqlitedb", "sas_folder"
    val path: String,
    val uriString: String? = null,
    val minZoom: Int = 0,
    val maxZoom: Int = 20,
    val bounds: DoubleArray? = null, // [west, south, east, north]
    val format: String = "png",
    val isDem: Boolean = false
)

class OfflineTileEngine(private val context: Context) {

    val sources = ConcurrentHashMap<String, OfflineLayerSource>()
    private val dbConnections = ConcurrentHashMap<String, SQLiteDatabase>()
    private val dbZoomInverted = ConcurrentHashMap<String, Boolean>()
    private val hgtFiles = ConcurrentHashMap<String, File>()

    val baseAppDir: File by lazy {
        val root = Environment.getExternalStorageDirectory()
        File(root, "Alpine3D").apply {
            if (!exists()) mkdirs()
            File(this, "maps").mkdirs()
            File(this, "dem").mkdirs()
            File(this, "landmarks").mkdirs()
        }
    }

    init {
        scanDefaultDirectories()
    }

    fun scanDefaultDirectories() {
        try {
            val mapsDir = File(baseAppDir, "maps")
            mapsDir.listFiles()?.forEach { file ->
                if (file.isFile) {
                    val lower = file.name.lowercase(Locale.US)
                    if (lower.endsWith(".mbtiles")) {
                        registerSqliteMap(file.absolutePath, file.nameWithoutExtension, "mbtiles")
                    } else if (lower.endsWith(".sqlitedb") || lower.endsWith(".sqlite") || lower.endsWith(".db")) {
                        registerSqliteMap(file.absolutePath, file.nameWithoutExtension, "sqlitedb")
                    }
                } else if (file.isDirectory) {
                    registerSasFolder(file.absolutePath, file.name, null)
                }
            }

            // Also scan default SAS.Planet folder if present on internal storage
            val sasDefault = File(Environment.getExternalStorageDirectory(), "SASPlanet/cache")
            if (sasDefault.exists() && sasDefault.isDirectory) {
                sasDefault.listFiles()?.filter { it.isDirectory }?.forEach { cacheSub ->
                    registerSasFolder(cacheSub.absolutePath, "SAS: ${cacheSub.name}", null)
                }
            }

            // Scan SRTM .hgt elevation files
            val demDir = File(baseAppDir, "dem")
            demDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.lowercase(Locale.US).endsWith(".hgt")) {
                    registerHgtFile(file)
                }
            }
        } catch (_: Exception) {
        }
    }

    fun registerHgtFile(file: File): Boolean {
        val key = file.nameWithoutExtension.uppercase(Locale.US)
        if (key.matches(Regex("^[NS]\d{2}[EW]\d{3}$"))) {
            hgtFiles[key] = file
            return true
        }
        return false
    }

    fun hasDemData(): Boolean = hgtFiles.isNotEmpty() || sources.values.any { it.isDem }

    fun registerSqliteMap(filePath: String, displayName: String, type: String): OfflineLayerSource? {
        val file = File(filePath)
        if (!file.exists()) return null
        val id = "src_${file.absolutePath.hashCode().toUInt()}"
        if (sources.containsKey(id)) return sources[id]

        return try {
            val db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            dbConnections[id] = db

            var minZoom = 0
            var maxZoom = 20
            var bounds: DoubleArray? = null
            var format = "png"
            var isDem = displayName.lowercase(Locale.US).contains("dem") ||
                        displayName.lowercase(Locale.US).contains("terrain") ||
                        displayName.lowercase(Locale.US).contains("srtm")

            if (type == "mbtiles") {
                try {
                    db.rawQuery("SELECT name, value FROM metadata", null).use { cursor ->
                        while (cursor.moveToNext()) {
                            val k = cursor.getString(0)?.lowercase(Locale.US) ?: continue
                            val v = cursor.getString(1) ?: continue
                            when (k) {
                                "minzoom" -> minZoom = v.toIntOrNull() ?: minZoom
                                "maxzoom" -> maxZoom = v.toIntOrNull() ?: maxZoom
                                "format" -> format = v.lowercase(Locale.US)
                                "type" -> if (v.equals("dem", true) || v.equals("terrain", true)) isDem = true
                                "bounds" -> {
                                    val parts = v.split(",").mapNotNull { it.trim().toDoubleOrNull() }
                                    if (parts.size == 4) bounds = parts.toDoubleArray()
                                }
                            }
                        }
                    }
                } catch (_: Exception) { }
            } else {
                // RMaps / Locus / SAS.Planet .sqlitedb schema check
                var inverted = true
                try {
                    db.rawQuery("SELECT minzoom, maxzoom FROM info LIMIT 1", null).use { cursor ->
                        if (cursor.moveToFirst()) {
                            val z1 = cursor.getInt(0)
                            val z2 = cursor.getInt(1)
                            // In RMaps/SAS.Planet sqlitedb, z is often stored as (17 - zoom)
                            if (z1 in 0..22 && z2 in 0..22) {
                                minZoom = min(z1, z2)
                                maxZoom = max(z1, z2)
                            }
                        }
                    }
                } catch (_: Exception) { }

                try {
                    db.rawQuery("SELECT z FROM tiles LIMIT 1", null).use { c ->
                        if (c.moveToFirst()) {
                            val sampleZ = c.getInt(0)
                            // Heuristic: SAS.Planet / RMaps stores zoom 1..17 as 17-zoom
                            inverted = sampleZ in 0..17
                        }
                    }
                } catch (_: Exception) { }
                dbZoomInverted[id] = inverted
            }

            val source = OfflineLayerSource(
                id = id,
                name = displayName,
                type = type,
                path = file.absolutePath,
                minZoom = minZoom,
                maxZoom = maxZoom,
                bounds = bounds,
                format = format,
                isDem = isDem
            )
            sources[id] = source
            source
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun registerSasFolder(folderPath: String, displayName: String, uriString: String?): OfflineLayerSource {
        val keyStr = folderPath.ifEmpty { uriString ?: displayName }
        val id = "sas_${keyStr.hashCode().toUInt()}"
        val existing = sources[id]
        if (existing != null) return existing

        val source = OfflineLayerSource(
            id = id,
            name = displayName,
            type = "sas_folder",
            path = folderPath,
            uriString = uriString,
            minZoom = 0,
            maxZoom = 21,
            format = "jpg"
        )
        sources[id] = source
        return source
    }

    fun removeSource(id: String) {
        sources.remove(id)
        dbConnections.remove(id)?.close()
        dbZoomInverted.remove(id)
    }

    fun getSourcesJson(): String {
        val arr = JSONArray()
        sources.values.forEach { s ->
            val obj = JSONObject()
            obj.put("id", s.id)
            obj.put("name", s.name)
            obj.put("type", s.type)
            obj.put("path", s.path)
            obj.put("minZoom", s.minZoom)
            obj.put("maxZoom", s.maxZoom)
            obj.put("isDem", s.isDem)
            if (s.bounds != null && s.bounds.size == 4) {
                val b = JSONArray()
                s.bounds.forEach { b.put(it) }
                obj.put("bounds", b)
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    fun getTileBytes(sourceId: String, z: Int, x: Int, y: Int): Pair<ByteArray, String>? {
        val src = sources[sourceId] ?: return null
        return when (src.type) {
            "mbtiles" -> readMbTiles(sourceId, z, x, y, src.format)
            "sqlitedb" -> readSqliteDb(sourceId, z, x, y)
            "sas_folder" -> readSasFolderTile(src, z, x, y)
            else -> null
        }
    }

    private fun readMbTiles(sourceId: String, z: Int, x: Int, y: Int, defaultFormat: String): Pair<ByteArray, String>? {
        val db = dbConnections[sourceId] ?: return null
        val tmsY = (1 shl z) - 1 - y
        return try {
            db.rawQuery(
                "SELECT tile_data FROM tiles WHERE zoom_level = ? AND tile_column = ? AND tile_row = ? LIMIT 1",
                arrayOf(z.toString(), x.toString(), tmsY.toString())
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    val bytes = cursor.getBlob(0)
                    if (bytes != null && bytes.isNotEmpty()) {
                        Pair(bytes, detectMimeType(bytes, defaultFormat))
                    } else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readSqliteDb(sourceId: String, z: Int, x: Int, y: Int): Pair<ByteArray, String>? {
        val db = dbConnections[sourceId] ?: return null
        val invertedFirst = dbZoomInverted[sourceId] ?: true
        val zCandidates = if (invertedFirst) listOf(17 - z, z) else listOf(z, 17 - z)

        for (queryZ in zCandidates) {
            try {
                db.rawQuery(
                    "SELECT image FROM tiles WHERE x = ? AND y = ? AND z = ? LIMIT 1",
                    arrayOf(x.toString(), y.toString(), queryZ.toString())
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        val bytes = cursor.getBlob(0)
                        if (bytes != null && bytes.isNotEmpty()) {
                            return Pair(bytes, detectMimeType(bytes, "jpg"))
                        }
                    }
                }
            } catch (_: Exception) { }
        }
        return null
    }

    private fun readSasFolderTile(src: OfflineLayerSource, z: Int, x: Int, y: Int): Pair<ByteArray, String>? {
        val exts = listOf("jpg", "png", "webp", "jpeg", "tile")
        // 1. Direct File System Access (fast, works when MANAGE_EXTERNAL_STORAGE is granted)
        if (src.path.isNotEmpty()) {
            val root = File(src.path)
            if (root.exists() && root.isDirectory) {
                val sasZ = z + 1
                val xFolder = x / 1024
                val yFolder = y / 1024
                for (ext in exts) {
                    // Format A: SAS.Planet native cache (z{z+1}/{x/1024}/x{x}/{y/1024}/y{y}.ext)
                    val fSas = File(root, "z$sasZ/$xFolder/x$x/$yFolder/y$y.$ext")
                    if (fSas.exists() && fSas.isFile) {
                        val bytes = fSas.readBytes()
                        return Pair(bytes, detectMimeType(bytes, ext))
                    }
                    // Format B: Standard XYZ cache ({z}/{x}/{y}.ext)
                    val fXyz = File(root, "$z/$x/$y.$ext")
                    if (fXyz.exists() && fXyz.isFile) {
                        val bytes = fXyz.readBytes()
                        return Pair(bytes, detectMimeType(bytes, ext))
                    }
                }
            }
        }

        // 2. Fallback to Android SAF DocumentFile if opened via system picker without All Files permission
        if (!src.uriString.isNullOrEmpty()) {
            try {
                val treeUri = Uri.parse(src.uriString)
                val rootDoc = DocumentFile.fromTreeUri(context, treeUri) ?: return null
                val sasZ = z + 1
                val xFolder = x / 1024
                val yFolder = y / 1024

                // Try SAS.Planet path
                val sasDir = rootDoc.findFile("z$sasZ")
                    ?.findFile("$xFolder")
                    ?.findFile("x$x")
                    ?.findFile("$yFolder")
                if (sasDir != null) {
                    for (ext in exts) {
                        val tileDoc = sasDir.findFile("y$y.$ext")
                        if (tileDoc != null && tileDoc.exists()) {
                            context.contentResolver.openInputStream(tileDoc.uri)?.use { input ->
                                val bytes = input.readBytes()
                                return Pair(bytes, detectMimeType(bytes, ext))
                            }
                        }
                    }
                }

                // Try XYZ path
                val xyzDir = rootDoc.findFile("$z")?.findFile("$x")
                if (xyzDir != null) {
                    for (ext in exts) {
                        val tileDoc = xyzDir.findFile("$y.$ext")
                        if (tileDoc != null && tileDoc.exists()) {
                            context.contentResolver.openInputStream(tileDoc.uri)?.use { input ->
                                val bytes = input.readBytes()
                                return Pair(bytes, detectMimeType(bytes, ext))
                            }
                        }
                    }
                }
            } catch (_: Exception) { }
        }
        return null
    }

    private fun detectMimeType(bytes: ByteArray, fallbackExt: String): String {
        if (bytes.size >= 4) {
            if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()) return "image/png"
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) return "image/jpeg"
            if (bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte()) return "image/webp"
        }
        return when (fallbackExt.lowercase(Locale.US)) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
    }

    /**
     * Synthesizes a 256x256 Terrarium RGB PNG tile from local SRTM .hgt files
     * so MapLibre's 3D terrain relief works 100% offline!
     */
    fun getHgtTerrariumTile(z: Int, x: Int, y: Int): ByteArray? {
        if (hgtFiles.isEmpty()) return null
        val size = 256
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(size * size)
        val n = 2.0.pow(z.toDouble())
        var hasValidSample = false

        for (py in 0 until size) {
            val latRad = atan(sinh(PI * (1.0 - 2.0 * (y + py / 256.0) / n)))
            val lat = Math.toDegrees(latRad)
            for (px in 0 until size) {
                val lon = (x + px / 256.0) / n * 360.0 - 180.0
                val elev = sampleHgtElevation(lat, lon)
                if (elev != null) hasValidSample = true
                val h = (elev ?: 0.0) + 32768.0
                val r = floor(h / 256.0).toInt().coerceIn(0, 255)
                val g = floor(h % 256.0).toInt().coerceIn(0, 255)
                val b = floor((h - floor(h)) * 256.0).toInt().coerceIn(0, 255)
                pixels[py * size + px] = Color.rgb(r, g, b)
            }
        }

        if (!hasValidSample) {
            bitmap.recycle()
            return null
        }

        bitmap.setPixels(pixels, 0, size, 0, 0, size, size)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    fun sampleHgtElevation(lat: Double, lon: Double): Double? {
        val latFloor = floor(lat).toInt()
        val lonFloor = floor(lon).toInt()
        val ns = if (latFloor >= 0) "N" else "S"
        val ew = if (lonFloor >= 0) "E" else "W"
        val key = String.format(Locale.US, "%s%02d%s%03d", ns, abs(latFloor), ew, abs(lonFloor))
        val file = hgtFiles[key] ?: return null

        val len = file.length()
        val samples = when (len) {
            25934402L -> 3601 // SRTM1 (1 arc-second)
            2884802L -> 1201  // SRTM3 (3 arc-second)
            else -> return null
        }

        val rowFrac = (1.0 - (lat - latFloor)) * (samples - 1)
        val colFrac = (lon - lonFloor) * (samples - 1)
        val r0 = rowFrac.toInt().coerceIn(0, samples - 2)
        val c0 = colFrac.toInt().coerceIn(0, samples - 2)
        val dr = rowFrac - r0
        val dc = colFrac - c0

        return try {
            RandomAccessFile(file, "r").use { raf ->
                fun readSample(r: Int, c: Int): Double {
                    val pos = ((r * samples + c) * 2).toLong()
                    raf.seek(pos)
                    val b1 = raf.read()
                    val b2 = raf.read()
                    if (b1 < 0 || b2 < 0) return 0.0
                    val value = ((b1 shl 8) or (b2 and 0xFF)).toShort().toInt()
                    return if (value == -32768) 0.0 else value.toDouble()
                }
                val h00 = readSample(r0, c0)
                val h01 = readSample(r0, c0 + 1)
                val h10 = readSample(r0 + 1, c0)
                val h11 = readSample(r0 + 1, c0 + 1)
                val h0 = h00 * (1 - dc) + h01 * dc
                val h1 = h10 * (1 - dc) + h11 * dc
                h0 * (1 - dr) + h1 * dr
            }
        } catch (_: Exception) {
            null
        }
    }
}
