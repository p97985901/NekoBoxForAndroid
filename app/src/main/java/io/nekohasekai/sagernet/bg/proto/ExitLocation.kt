package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.database.ProxyEntity
import org.json.JSONObject
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Session-scoped results: these values are only populated by a successful proxied IP lookup. */
object ExitLocationStore {
    data class Location(val ip: String, val countryCode: String, val country: String, val city: String) {
        val flag: String get() = countryCode.fold("") { out, c ->
            out + String(Character.toChars(0x1F1E6 + c.code - 'A'.code))
        }

        fun searchableTerms(): Set<String> = buildSet {
            add(country.lowercase(Locale.ROOT))
            add(Locale("", countryCode).getDisplayCountry(Locale.ENGLISH).lowercase(Locale.ROOT))
            add(countryCode.lowercase(Locale.ROOT))
            if (countryCode == "GB") add("uk")
        }
    }

    private val locations = ConcurrentHashMap<Long, Location>()
    private val measuredLatencies = ConcurrentHashMap<Long, Int>()
    private val tcpPingResults = ConcurrentHashMap<Long, Int>()
    @Volatile private var bestProfileId: Long? = null

    fun get(profileId: Long): Location? = locations[profileId]
    fun measuredLatency(profileId: Long): Int? = measuredLatencies[profileId]
    fun tcpPing(profileId: Long): Int? = tcpPingResults[profileId]
    fun recordLatency(profileId: Long, latencyMs: Int) {
        measuredLatencies[profileId] = latencyMs
        tcpPingResults.remove(profileId)
    }
    fun recordTcpPing(profileId: Long, latencyMs: Int) {
        tcpPingResults[profileId] = latencyMs
        measuredLatencies.remove(profileId)
    }
    fun isBest(profileId: Long): Boolean = bestProfileId == profileId
    fun clearBest() { bestProfileId = null }
    fun markBest(profileId: Long?) { bestProfileId = profileId }
    fun beginTest(profileId: Long) {
        locations.remove(profileId)
        measuredLatencies.remove(profileId)
        tcpPingResults.remove(profileId)
        bestProfileId = null
    }

    fun parseAndStore(profile: ProxyEntity, json: String): Location? {
        return try {
            val value = JSONObject(json)
            if (!value.optBoolean("success", false)) return null
            val rawIp = value.optString("ip", "").trim()
            val isIpv4 = rawIp.matches(Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}"))
            val isIpv6 = rawIp.contains(':') && rawIp.matches(Regex("[0-9a-fA-F:.]+"))
            if (!isIpv4 && !isIpv6) return null
            val address = InetAddress.getByName(rawIp)
            if (address.hostAddress != rawIp && isIpv4) return null
            if (!isPublicAddress(address)) return null
            val rawCode = value.optString("country_code", "").uppercase(Locale.ROOT)
            val code = if (rawCode == "UK") "GB" else rawCode
            if (code !in ISO_COUNTRIES) return null
            val localizedCountry = Locale("", code).getDisplayCountry(Locale.getDefault())
            if (localizedCountry.isBlank() || localizedCountry == code) return null
            val cityOrRegion = value.optString("city", "").trim()
                .ifBlank { value.optString("region", "").trim() }
            Location(rawIp, code, localizedCountry, cityOrRegion)
                .also { locations[profile.id] = it }
        } catch (_: Exception) {
            null
        }
    }

    fun searchTerms(profile: ProxyEntity): Set<String> = buildSet {
        add(profile.displayName().lowercase(Locale.ROOT))
        add(profile.displayType().lowercase(Locale.ROOT))
        add(profile.displayAddress().lowercase(Locale.ROOT))
        get(profile.id)?.searchableTerms()?.forEach { add(it) }
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        val bytes = address.address
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 0xff
            val b = bytes[1].toInt() and 0xff
            val c = bytes[2].toInt() and 0xff
            if (a == 0 || a == 10 || a == 127 || a >= 224 ||
                (a == 100 && b in 64..127) ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && (b == 0 || b == 168)) ||
                (a == 198 && (b in 18..19 || b == 51 && c == 100)) ||
                (a == 203 && b == 0 && c == 113)
            ) return false
        } else if (bytes.size == 16) {
            val first = bytes[0].toInt() and 0xff
            val second = bytes[1].toInt() and 0xff
            if ((first and 0xfe) == 0xfc || first == 0xfe && (second and 0xc0) == 0x80 ||
                first == 0x20 && second == 0x01 &&
                (bytes[2].toInt() and 0xff) == 0x0d && (bytes[3].toInt() and 0xff) == 0xb8
            ) return false
        }
        return true
    }

    private val ISO_COUNTRIES = Locale.getISOCountries().toSet()
}
