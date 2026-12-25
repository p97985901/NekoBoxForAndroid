package io.nekohasekai.sagernet.database

import android.content.Context
import androidx.room.Room
import io.nekohasekai.sagernet.bg.proto.ExitLocationStore
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Persistence test for connection-test results: results saved through
 * [ExitLocationStore] must survive an app restart (fresh in-memory store +
 * fresh database handle) and be restored by [ExitLocationStore.load].
 */
@RunWith(RobolectricTestRunner::class)
// Use a plain Application: the manifest's SagerNet.onCreate boots native
// Libcore, which is not available in a JVM unit test.
@Config(sdk = [35], application = android.app.Application::class)
class TestResultPersistenceTest {

    private lateinit var context: Context
    private lateinit var dbFile: java.io.File
    private var database: SagerDatabase? = null

    @Before
    fun setUp() {
        context = org.robolectric.RuntimeEnvironment.getApplication()
        dbFile = context.getDatabasePath("test_results_persistence.db")
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        database = openDatabase()
        ExitLocationStore.attach(database!!.testResultDao())
        // clear any state left over from previous tests (fresh process simulation)
        ExitLocationStore.load()
    }

    @After
    fun tearDown() {
        ExitLocationStore.detach()
        database?.close()
        database = null
        dbFile.delete()
    }

    private fun openDatabase(): SagerDatabase {
        return Room.databaseBuilder(context, SagerDatabase::class.java, dbFile.name)
            .allowMainThreadQueries()
            .build()
    }

    /** Simulate app process death + reopen: fresh DB handle and fresh store memory. */
    private fun reopenStore() {
        ExitLocationStore.detach()
        database?.close()
        database = openDatabase()
        ExitLocationStore.attach(database!!.testResultDao())
        ExitLocationStore.load()
    }

    private fun profile(profileId: Long): ProxyEntity {
        val bean = SOCKSBean().apply {
            name = "Test Profile $profileId"
            serverAddress = "198.51.100.$profileId"
            serverPort = 1080
            initializeDefaultValues()
        }
        return ProxyEntity(groupId = 1L).apply {
            id = profileId
            putBean(bean)
        }
    }

    @Test
    fun saveThenReopenRestoresLatencyExitAndCountry() {
        val profileId = 42L
        val fingerprint = ExitLocationStore.identityFingerprint(profile(profileId))

        // completed real-latency test with exit location
        ExitLocationStore.recordLatency(profileId, 97, fingerprint)
        ExitLocationStore.recordLocation(
            profileId,
            ExitLocationStore.Location("203.0.113.9", "GB", "英国", "London"),
            fingerprint,
        )
        ExitLocationStore.markBest(profileId)

        // app is killed and reopened
        reopenStore()

        // real latency restored
        assertEquals(97, ExitLocationStore.measuredLatency(profileId))
        // exit location restored
        val location = ExitLocationStore.get(profileId)
        assertNotNull(location)
        assertEquals("203.0.113.9", location!!.ip)
        assertEquals("GB", location.countryCode)
        assertEquals("英国", location.country)
        assertEquals("London", location.city)
        // status + best mark restored
        assertEquals(ExitLocationStore.STATUS_OK, ExitLocationStore.testStatus(profileId))
        assertTrue(ExitLocationStore.isBest(profileId))
        // country search uses restored exit country (Chinese, English, code)
        val terms = ExitLocationStore.searchTerms(profile(profileId))
        assertTrue(terms.contains("英国"))
        assertTrue(terms.contains("united kingdom"))
        assertTrue(terms.contains("gb"))
        assertTrue(terms.contains("uk"))
    }

    @Test
    fun timeoutAndFailureUpdateOnlyStatus() {
        val profileId = 43L
        val fingerprint = "fp-43"
        ExitLocationStore.recordLatency(profileId, 123, fingerprint)
        ExitLocationStore.recordLocation(
            profileId,
            ExitLocationStore.Location("203.0.113.10", "US", "美国", "New York"),
            fingerprint,
        )

        ExitLocationStore.recordStatus(profileId, ExitLocationStore.STATUS_TIMEOUT)

        val record = database!!.testResultDao().getByProfileId(profileId)
        assertNotNull(record)
        assertEquals(ExitLocationStore.STATUS_TIMEOUT, record!!.status)
        // latency and exit info are untouched
        assertEquals(123, record.realLatencyMs)
        assertEquals("203.0.113.10", record.exitIp)
        assertEquals("US", record.countryCode)

        ExitLocationStore.recordStatus(profileId, ExitLocationStore.STATUS_FAILED)
        val record2 = database!!.testResultDao().getByProfileId(profileId)
        assertNotNull(record2)
        assertEquals(ExitLocationStore.STATUS_FAILED, record2!!.status)
        assertEquals(123, record2.realLatencyMs)
        assertEquals("203.0.113.10", record2.exitIp)
    }

    @Test
    fun missingExitInfoDoesNotWipeRecord() {
        val profileId = 44L
        // latency measured but exit lookup missing: record is still written
        ExitLocationStore.recordLatency(profileId, 55, "fp-44")
        var record = database!!.testResultDao().getByProfileId(profileId)
        assertNotNull(record)
        assertEquals(55, record!!.realLatencyMs)
        assertEquals("", record.exitIp)

        // exit info arrives later and fills the same record
        ExitLocationStore.recordLocation(
            profileId,
            ExitLocationStore.Location("203.0.113.11", "DE", "德国", "Berlin"),
            "fp-44",
        )
        record = database!!.testResultDao().getByProfileId(profileId)
        assertNotNull(record)
        assertEquals(55, record!!.realLatencyMs)
        assertEquals("203.0.113.11", record.exitIp)
        assertEquals("DE", record.countryCode)
        assertEquals("德国", record.countryName)
        assertEquals("Berlin", record.city)
    }

    @Test
    fun retestOverwritesOnlyThatProfileRecord() {
        val profileA = 10L
        val profileB = 20L
        ExitLocationStore.recordLatency(profileA, 100, "fp-a")
        ExitLocationStore.recordLocation(
            profileA,
            ExitLocationStore.Location("203.0.113.20", "SG", "新加坡", "Singapore"),
            "fp-a",
        )
        ExitLocationStore.recordLatency(profileB, 200, "fp-b")

        // retest only profile A: its record is overwritten, B is untouched
        ExitLocationStore.recordLatency(profileA, 33, "fp-a")
        ExitLocationStore.recordLocation(
            profileA,
            ExitLocationStore.Location("198.51.100.20", "JP", "日本", "Tokyo"),
            "fp-a",
        )

        val recordA = database!!.testResultDao().getByProfileId(profileA)
        assertNotNull(recordA)
        assertEquals(33, recordA!!.realLatencyMs)
        assertEquals("198.51.100.20", recordA.exitIp)
        assertEquals("JP", recordA.countryCode)

        val recordB = database!!.testResultDao().getByProfileId(profileB)
        assertNotNull(recordB)
        assertEquals(200, recordB!!.realLatencyMs)
    }

    @Test
    fun identityChangeInvalidatesOnlyThatRecord() {
        val profileA = 30L
        val profileB = 40L
        val beanA = SOCKSBean().apply {
            name = "Identity A"
            serverAddress = "198.51.100.30"
            serverPort = 1080
            initializeDefaultValues()
        }
        val entityA = ProxyEntity(groupId = 1L).apply { id = profileA; putBean(beanA) }
        ExitLocationStore.recordLatency(profileA, 77, ExitLocationStore.identityFingerprint(entityA))
        ExitLocationStore.recordLatency(profileB, 88, "fp-b")

        // config/subscription identity change for profile A only
        beanA.serverAddress = "198.51.100.99"
        ExitLocationStore.invalidateIfIdentityChanged(entityA)

        assertNull(database!!.testResultDao().getByProfileId(profileA))
        assertNull(ExitLocationStore.measuredLatency(profileA))

        // other profiles' records are unaffected
        val recordB = database!!.testResultDao().getByProfileId(profileB)
        assertNotNull(recordB)
        assertEquals(88, recordB!!.realLatencyMs)
        assertFalse(ExitLocationStore.isBest(profileA))
    }

    @Test
    fun bestMarkIsPersistedAndCleared() {
        val profileA = 50L
        val profileB = 60L
        ExitLocationStore.recordLatency(profileA, 10, "fp-a")
        ExitLocationStore.recordLatency(profileB, 20, "fp-b")
        ExitLocationStore.markBest(profileA)

        reopenStore()
        assertTrue(ExitLocationStore.isBest(profileA))
        assertFalse(ExitLocationStore.isBest(profileB))

        ExitLocationStore.markBest(profileB)
        reopenStore()
        assertFalse(ExitLocationStore.isBest(profileA))
        assertTrue(ExitLocationStore.isBest(profileB))
    }

    @Test
    fun profileAndGroupDeletionRemovesRecords() {
        val profileId = 70L
        ExitLocationStore.recordLatency(profileId, 42, "fp-70")
        assertTrue(database!!.testResultDao().getByProfileId(profileId) != null)

        ExitLocationStore.deleteRecord(profileId)
        assertNull(database!!.testResultDao().getByProfileId(profileId))

        // group deletion removes records of all profiles in the group
        database!!.proxyDao().addProxy(
            ProxyEntity(groupId = 1L).apply {
                putBean(SOCKSBean().apply {
                    name = "Grouped Profile"
                    serverAddress = "198.51.100.71"
                    serverPort = 1080
                    initializeDefaultValues()
                })
            }
        )
        val groupedProfileId = SagerDatabase.proxyDao.getIdsByGroup(1L).first()
        ExitLocationStore.recordLatency(groupedProfileId, 43, "fp-grouped")
        assertTrue(database!!.testResultDao().getByProfileId(groupedProfileId) != null)

        ExitLocationStore.deleteForGroup(1L)
        assertNull(database!!.testResultDao().getByProfileId(groupedProfileId))
    }

}
