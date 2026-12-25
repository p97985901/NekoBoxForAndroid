package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.TestResult
import io.nekohasekai.sagernet.database.TestResultDao
import io.nekohasekai.sagernet.fmt.toUniversalLink
import org.json.JSONObject
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Test-result store.
 *
 * Values are kept in memory for fast reads during the session and written
 * through to the [SagerDatabase] `test_results` table so that results survive
 * an app restart: [load] restores everything from the database at startup.
 */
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

    const val STATUS_OK = "ok"
    const val STATUS_TIMEOUT = "timeout"
    const val STATUS_FAILED = "failed"

    private val locations = ConcurrentHashMap<Long, Location>()
    private val measuredLatencies = ConcurrentHashMap<Long, Int>()
    private val tcpPingResults = ConcurrentHashMap<Long, Int>()
    private val statuses = ConcurrentHashMap<Long, String>()
    @Volatile private var bestProfileId: Long? = null

    @Volatile
    private var attachedDatabase: SagerDatabase? = null

    private fun dao(): TestResultDao? {
        attachedDatabase?.let { return it.testResultDao() }
        return try {
            SagerDatabase.testResultDao
        } catch (_: Exception) {
            null
        }
    }

    private fun proxyDao(): ProxyEntity.Dao? {
        attachedDatabase?.let { return it.proxyDao() }
        return try {
            SagerDatabase.proxyDao
        } catch (_: Exception) {
            null
        }
    }

    /** Attach an explicit database (used by unit tests; normally the Room database is used). */
    fun attach(database: SagerDatabase) {
        attachedDatabase = database
    }

    /** Detach an explicitly attached database. */
    fun detach() {
        attachedDatabase = null
    }

    // ---- in-memory read API ----

    fun get(profileId: Long): Location? = locations[profileId]
    fun measuredLatency(profileId: Long): Int? = measuredLatencies[profileId]
    fun tcpPing(profileId: Long): Int? = tcpPingResults[profileId]
    fun testStatus(profileId: Long): String? = statuses[profileId]
    fun isBest(profileId: Long): Boolean = bestProfileId == profileId

    // ---- write-through API ----

    /** Identity fingerprint of the profile's current config (used to invalidate stale records). */
    fun identityFingerprint(profile: ProxyEntity): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = digest.digest(profile.requireBean().toUniversalLink().toByteArray(Charsets.UTF_8))
            bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        } catch (_: Exception) {
            profile.requireBean().toUniversalLink()
        }
    }

    fun recordLatency(profileId: Long, latencyMs: Int, identityFingerprint: String) {
        measuredLatencies[profileId] = latencyMs
        tcpPingResults.remove(profileId)
        val db = dao() ?: return
        val existing = runCatching { db.getByProfileId(profileId) }.getOrNull()
        val record = TestResult(
            profileId = profileId,
            realLatencyMs = latencyMs,
            tcpPingMs = 0,
            status = STATUS_OK,
            exitIp = existing?.exitIp ?: "",
            countryCode = existing?.countryCode ?: "",
            countryName = existing?.countryName ?: "",
            city = existing?.city ?: "",
            testTimeMillis = System.currentTimeMillis(),
            best = existing?.best ?: false,
            identityFingerprint = identityFingerprint,
        )
        runCatching {
            if (existing != null) db.update(record) else db.insert(record)
        }
    }

    fun recordTcpPing(profileId: Long, latencyMs: Int, identityFingerprint: String) {
        tcpPingResults[profileId] = latencyMs
        measuredLatencies.remove(profileId)
        val db = dao() ?: return
        val existing = runCatching { db.getByProfileId(profileId) }.getOrNull()
        val record = TestResult(
            profileId = profileId,
            realLatencyMs = 0,
            tcpPingMs = latencyMs,
            status = STATUS_OK,
            exitIp = existing?.exitIp ?: "",
            countryCode = existing?.countryCode ?: "",
            countryName = existing?.countryName ?: "",
            city = existing?.city ?: "",
            testTimeMillis = System.currentTimeMillis(),
            best = existing?.best ?: false,
            identityFingerprint = identityFingerprint,
        )
        runCatching {
            if (existing != null) db.update(record) else db.insert(record)
        }
    }

    /** Persist exit location info, keeping any other stored fields (missing info never wipes the record). */
    fun recordLocation(profileId: Long, location: Location, identityFingerprint: String) {
        locations[profileId] = location
        val db = dao() ?: return
        val existing = runCatching { db.getByProfileId(profileId) }.getOrNull()
        val record = TestResult(
            profileId = profileId,
            realLatencyMs = existing?.realLatencyMs ?: 0,
            tcpPingMs = existing?.tcpPingMs ?: 0,
            status = existing?.status ?: STATUS_OK,
            exitIp = location.ip,
            countryCode = location.countryCode,
            countryName = location.country,
            city = location.city,
            testTimeMillis = existing?.testTimeMillis ?: System.currentTimeMillis(),
            best = existing?.best ?: false,
            identityFingerprint = identityFingerprint,
        )
        runCatching {
            if (existing != null) db.update(record) else db.insert(record)
        }
    }

    /** Timeout / failure outcome: update only the status, keep latency and exit info intact. */
    fun recordStatus(profileId: Long, status: String) {
        statuses[profileId] = status
        val db = dao() ?: return
        runCatching {
            val existing = db.getByProfileId(profileId)
            if (existing != null) {
                existing.status = status
                db.update(existing)
            } else {
                db.insert(TestResult(
                    profileId = profileId,
                    status = status,
                    identityFingerprint = "",
                ))
            }
        }
    }

    fun clearBest() {
        bestProfileId = null
        runCatching { dao()?.clearBestAll() }
    }

    fun markBest(profileId: Long?) {
        bestProfileId = profileId
        if (profileId != null) runCatching {
            dao()?.apply {
                clearBestAll()
                markBest(profileId)
            }
        }
    }

    fun beginTest(profileId: Long) {
        locations.remove(profileId)
        measuredLatencies.remove(profileId)
        tcpPingResults.remove(profileId)
        statuses.remove(profileId)
    }

    // ---- lifecycle ----

    /** Restore all persisted results (called at app startup). */
    fun load() {
        val db = dao() ?: return
        locations.clear()
        measuredLatencies.clear()
        tcpPingResults.clear()
        statuses.clear()
        bestProfileId = null
        runCatching {
            for (record in db.getAll()) {
                if (record.realLatencyMs > 0) measuredLatencies[record.profileId] = record.realLatencyMs
                if (record.tcpPingMs > 0) tcpPingResults[record.profileId] = record.tcpPingMs
                if (record.status.isNotBlank()) statuses[record.profileId] = record.status
                if (record.exitIp.isNotBlank()) {
                    locations[record.profileId] = Location(
                        record.exitIp,
                        record.countryCode,
                        record.countryName,
                        record.city,
                    )
                }
                if (record.best) bestProfileId = record.profileId
            }
        }
    }

    fun deleteRecord(profileId: Long) {
        locations.remove(profileId)
        measuredLatencies.remove(profileId)
        tcpPingResults.remove(profileId)
        statuses.remove(profileId)
        runCatching { dao()?.deleteByProfileId(profileId) }
    }

    fun deleteForGroup(groupId: Long) {
        val proxyDao = proxyDao() ?: return
        val profileIds = try {
            proxyDao.getIdsByGroup(groupId).toLongArray()
        } catch (_: Exception) {
            return
        }
        if (profileIds.isEmpty()) return
        for (profileId in profileIds) {
            locations.remove(profileId)
            measuredLatencies.remove(profileId)
            tcpPingResults.remove(profileId)
            statuses.remove(profileId)
        }
        runCatching { dao()?.deleteByProfileIds(profileIds) }
    }

    fun deleteForGroups(groupIds: LongArray) {
        if (groupIds.isEmpty()) return
        for (groupId in groupIds) deleteForGroup(groupId)
    }

    fun clearAll() {
        val db = dao() ?: return
        locations.clear()
        measuredLatencies.clear()
        tcpPingResults.clear()
        statuses.clear()
        bestProfileId = null
        runCatching {
            val all = db.getAll()
            if (all.isNotEmpty()) db.deleteByProfileIds(all.map { it.profileId }.toLongArray())
        }
    }

    /** Delete the stored record when the profile's config/subscription identity has changed. */
    fun invalidateIfIdentityChanged(profile: ProxyEntity) {
        val db = dao() ?: return
        val existing = runCatching { db.getByProfileId(profile.id) }.getOrNull() ?: return
        if (existing.identityFingerprint.isNotBlank() &&
            existing.identityFingerprint != identityFingerprint(profile)
        ) {
            deleteRecord(profile.id)
        }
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
            Location(rawIp, code, localizedCountry, cityOrRegion).also {
                recordLocation(profile.id, it, identityFingerprint(profile))
            }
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
