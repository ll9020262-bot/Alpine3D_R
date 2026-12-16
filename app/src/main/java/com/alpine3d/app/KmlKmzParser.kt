package com.alpine3d.app

import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.io.StringReader
import java.util.zip.ZipInputStream

object KmlKmzParser {

    fun parseToGeoJson(inputStream: InputStream, fileName: String): String {
        val lower = fileName.lowercase()
        val rawText = if (lower.endsWith(".kmz")) {
            extractKmlFromKmz(inputStream)
        } else {
            inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }

        if (lower.endsWith(".geojson") || lower.endsWith(".json")) {
            return rawText
        }

        return if (lower.endsWith(".gpx")) {
            parseGpxXml(rawText)
        } else {
            parseKmlXml(rawText)
        }
    }

    private fun extractKmlFromKmz(inputStream: InputStream): String {
        ZipInputStream(inputStream).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.lowercase().endsWith(".kml")) {
                    return zis.bufferedReader(Charsets.UTF_8).readText()
                }
                entry = zis.nextEntry
            }
        }
        return ""
    }

    private fun parseKmlXml(xml: String): String {
        val features = JSONArray()
        if (xml.isBlank()) return wrapFeatureCollection(features)

        try {
            val factory = XmlPullParserFactory.newInstance()
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))

            var eventType = parser.eventType
            var inPlacemark = false
            var currentTag = ""
            var name = "معلم"
            var desc = ""
            var geomType = ""

            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        currentTag = parser.name.lowercase()
                        when (currentTag) {
                            "placemark" -> {
                                inPlacemark = true
                                name = "معلم"
                                desc = ""
                                geomType = ""
                            }
                            "point", "linestring", "polygon" -> {
                                if (inPlacemark) geomType = currentTag
                            }
                        }
                    }
                    XmlPullParser.TEXT -> {
                        val text = parser.text?.trim() ?: ""
                        if (inPlacemark && text.isNotEmpty()) {
                            when (currentTag) {
                                "name" -> name = text
                                "description" -> desc = text
                                "coordinates" -> {
                                    val coords = parseKmlCoordinates(text)
                                    if (coords.isNotEmpty()) {
                                        val feature = buildFeature(name, desc, geomType, coords)
                                        if (feature != null) features.put(feature)
                                    }
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name.equals("placemark", ignoreCase = true)) {
                            inPlacemark = false
                        }
                        currentTag = ""
                    }
                }
                eventType = parser.next()
            }
        } catch (_: Exception) { }

        return wrapFeatureCollection(features)
    }

    private fun parseGpxXml(xml: String): String {
        val features = JSONArray()
        try {
            val factory = XmlPullParserFactory.newInstance()
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))

            var eventType = parser.eventType
            var trackName = "مسار GPX"
            var currentTag = ""
            val trackCoords = mutableListOf<List<Double>>()

            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        currentTag = parser.name.lowercase()
                        if (currentTag == "wpt" || currentTag == "trkpt" || currentTag == "rtept") {
                            val lat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull()
                            val lon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull()
                            if (lat != null && lon != null) {
                                if (currentTag == "wpt") {
                                    val f = buildFeature("نقطة GPX", "", "point", listOf(listOf(lon, lat, 0.0)))
                                    if (f != null) features.put(f)
                                } else {
                                    trackCoords.add(listOf(lon, lat, 0.0))
                                }
                            }
                        }
                    }
                    XmlPullParser.TEXT -> {
                        val t = parser.text?.trim() ?: ""
                        if (currentTag == "name" && t.isNotEmpty()) trackName = t
                    }
                    XmlPullParser.END_TAG -> currentTag = ""
                }
                eventType = parser.next()
            }

            if (trackCoords.size >= 2) {
                val f = buildFeature(trackName, "", "linestring", trackCoords)
                if (f != null) features.put(f)
            }
        } catch (_: Exception) { }
        return wrapFeatureCollection(features)
    }

    private fun parseKmlCoordinates(raw: String): List<List<Double>> {
        val list = mutableListOf<List<Double>>()
        raw.split(Regex("\s+")).forEach { token ->
            val parts = token.split(",")
            if (parts.size >= 2) {
                val lon = parts[0].toDoubleOrNull()
                val lat = parts[1].toDoubleOrNull()
                val alt = if (parts.size >= 3) parts[2].toDoubleOrNull() ?: 0.0 else 0.0
                if (lon != null && lat != null) {
                    list.add(listOf(lon, lat, alt))
                }
            }
        }
        return list
    }

    private fun buildFeature(name: String, desc: String, geomType: String, coords: List<List<Double>>): JSONObject? {
        val geom = JSONObject()
        when (geomType) {
            "point" -> {
                geom.put("type", "Point")
                val c = JSONArray().apply {
                    put(coords[0][0])
                    put(coords[0][1])
                }
                geom.put("coordinates", c)
            }
            "linestring" -> {
                geom.put("type", "LineString")
                val arr = JSONArray()
                coords.forEach { pt ->
                    arr.put(JSONArray().apply { put(pt[0]); put(pt[1]) })
                }
                geom.put("coordinates", arr)
            }
            "polygon" -> {
                geom.put("type", "Polygon")
                val ring = JSONArray()
                coords.forEach { pt ->
                    ring.put(JSONArray().apply { put(pt[0]); put(pt[1]) })
                }
                geom.put("coordinates", JSONArray().apply { put(ring) })
            }
            else -> return null
        }

        val props = JSONObject().apply {
            put("name", name)
            put("description", desc)
            put("elevation", coords.firstOrNull()?.getOrNull(2) ?: 0.0)
        }

        return JSONObject().apply {
            put("type", "Feature")
            put("properties", props)
            put("geometry", geom)
        }
    }

    private fun wrapFeatureCollection(features: JSONArray): String {
        return JSONObject().apply {
            put("type", "FeatureCollection")
            put("features", features)
        }.toString()
    }
}
