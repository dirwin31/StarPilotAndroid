package com.starpilot.auto.nav

import java.net.URLDecoder

/** What a navigation request from another app (Assistant, Maps links, contacts) asks for. */
internal sealed class NavRequest {
    data class Place(val place: NavPlace) : NavRequest()
    data class Query(val text: String) : NavRequest()
}

internal object GeoIntent {
    private val COORDS = Regex("""^\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*(?:\((.*)\))?\s*$""")

    /** Parses geo: and google.navigation: URIs; null when the URI carries nothing usable. */
    fun parse(uri: String?): NavRequest? {
        val raw = uri?.trim() ?: return null
        return when {
            raw.startsWith("geo:", ignoreCase = true) -> parseGeo(raw.substring(4))
            raw.startsWith("google.navigation:", ignoreCase = true) -> {
                val q = param(raw.substringAfter(':'), "q") ?: return null
                coordinates(q, null) ?: q.takeIf { it.isNotBlank() }?.let { NavRequest.Query(it.take(256)) }
            }
            else -> null
        }
    }

    private fun parseGeo(body: String): NavRequest? {
        val location = body.substringBefore('?')
        val q = if (body.contains('?')) param(body.substringAfter('?'), "q") else null
        if (q != null) {
            coordinates(q, null)?.let { return it }
            if (q.isNotBlank()) return NavRequest.Query(q.trim().take(256))
        }
        val point = coordinates(location.substringBefore(';'), null) as? NavRequest.Place ?: return null
        return if (point.place.point.lat == 0.0 && point.place.point.lon == 0.0) null else point
    }

    private fun coordinates(text: String, fallbackName: String?): NavRequest? {
        val match = COORDS.matchEntire(text) ?: return null
        val point = GeoPoint(match.groupValues[1].toDouble(), match.groupValues[2].toDouble())
        if (!point.valid) return null
        val label = match.groupValues.getOrNull(3)?.trim().takeUnless { it.isNullOrEmpty() } ?: fallbackName ?: "Dropped pin"
        return NavRequest.Place(NavPlace(label.take(256), point))
    }

    private fun param(query: String, name: String): String? = query.split('&').firstNotNullOfOrNull { pair ->
        val key = pair.substringBefore('=')
        if (key == name && pair.contains('=')) runCatching { URLDecoder.decode(pair.substringAfter('='), "UTF-8") }.getOrNull() else null
    }
}
