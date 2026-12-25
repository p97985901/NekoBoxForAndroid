package io.nekohasekai.sagernet.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update

/**
 * Persisted connection-test results, keyed by profile id.
 *
 * Stores the real-latency measurement (median of real HTTP requests through the
 * profile), the TCP ping fallback, the test outcome status, the detected exit
 * IP / country / city, the best mark, and an identity fingerprint of the
 * profile's config used to invalidate stale records after config/subscription
 * identity changes.
 */
@Entity(tableName = "test_results")
data class TestResult(
    @PrimaryKey var profileId: Long = 0L,
    var realLatencyMs: Int = 0,
    var tcpPingMs: Int = 0,
    var status: String = "ok",
    var exitIp: String = "",
    var countryCode: String = "",
    var countryName: String = "",
    var city: String = "",
    var testTimeMillis: Long = 0L,
    var best: Boolean = false,
    var identityFingerprint: String = "",
)

@Dao
interface TestResultDao {

    @Query("SELECT * FROM test_results")
    fun getAll(): List<TestResult>

    @Query("SELECT * FROM test_results WHERE profileId = :profileId")
    fun getByProfileId(profileId: Long): TestResult?

    @Insert
    fun insert(result: TestResult): Long

    @Update
    fun update(result: TestResult): Int

    @Query("DELETE FROM test_results WHERE profileId = :profileId")
    fun deleteByProfileId(profileId: Long)

    @Query("DELETE FROM test_results WHERE profileId IN (:profileIds)")
    fun deleteByProfileIds(profileIds: LongArray)

    @Query("UPDATE test_results SET best = 0")
    fun clearBestAll()

    @Query("UPDATE test_results SET best = 1 WHERE profileId = :profileId")
    fun markBest(profileId: Long)

}
