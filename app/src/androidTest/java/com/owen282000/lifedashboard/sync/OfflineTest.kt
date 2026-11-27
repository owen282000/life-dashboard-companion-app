package com.owen282000.lifedashboard.sync

import android.net.ConnectivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.owen282000.lifedashboard.HealthDataType.STEPS
import com.owen282000.lifedashboard.HealthSyncResult
import com.owen282000.lifedashboard.LogType
import com.owen282000.lifedashboard.PendingSyncStore
import com.owen282000.lifedashboard.SyncFailureNotifier
import com.owen282000.lifedashboard.SyncStatusStore
import com.owen282000.lifedashboard.appPreferences
import com.owen282000.lifedashboard.harness.AppStateRule
import com.owen282000.lifedashboard.harness.Await
import com.owen282000.lifedashboard.harness.HcFixture
import com.owen282000.lifedashboard.harness.HcFixture.Companion.ago
import com.owen282000.lifedashboard.harness.Receiver
import com.owen282000.lifedashboard.harness.ScreenTimeUse
import com.owen282000.lifedashboard.harness.TestSetup
import com.owen282000.lifedashboard.harness.Witness
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

/**
 * A phone without a network, in airplane mode or with Wi-Fi and mobile data off: a sync that
 * cannot reach the webhook then says nothing about the webhook, so it must not count towards
 * the failure notification. Its payload still waits in the outbox, and the dashboard still
 * shows that the sync did not go out.
 *
 * The webhook is the emulator's host (10.0.2.2), where Home Assistant would be: the [Receiver]
 * runs on the phone itself and stays reachable over loopback in airplane mode.
 */
@RunWith(AndroidJUnit4::class)
class OfflineTest {

    private val receiver = Receiver()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(receiver).around(AppStateRule()).around(Witness.Rule(receiver))

    private val context = TestSetup.context
    private val fixture = HcFixture(context)

    @Test
    fun syncsWithoutANetworkDoNotNotify() = runBlocking {
        HcFixture.awayFromMidnight()
        TestSetup.health(receiver, setOf(STEPS))
        context.appPreferences().setHealthWebhookUrls(listOf(OFF_PHONE + TestSetup.HEALTH_PATH))

        airplaneMode(true)
        try {
            repeat(SyncFailureNotifier.DEFAULT_THRESHOLD) { i ->
                fixture.insert(fixture.steps(100L + i, ago(40L - 5 * i), ago(37L - 5 * i)))
                assertEquals(HealthSyncResult.Queued(1), TestSetup.syncManager().performSync().getOrThrow())
            }
            assertEquals("no network is no outage of the webhook", 0, TestSetup.streak("HEALTH_CONNECT"))
            assertEquals(SyncFailureNotifier.DEFAULT_THRESHOLD, PendingSyncStore.forContext(context).size())
            assertEquals(SyncStatusStore.Outcome.FAILED, SyncStatusStore.read(context, LogType.HEALTH_CONNECT).outcome)
        } finally {
            airplaneMode(false)
        }

        // Back on the network the outbox goes out, as after any failed delivery.
        context.appPreferences().setHealthWebhookUrls(listOf(receiver.url(TestSetup.HEALTH_PATH)))
        TestSetup.syncManager().performSync().getOrThrow()
        assertEquals(0, PendingSyncStore.forContext(context).size())
        assertEquals(SyncStatusStore.Outcome.SUCCEEDED, SyncStatusStore.read(context, LogType.HEALTH_CONNECT).outcome)
    }

    /** The same unreachable webhook with a network does count: that is an outage. */
    @Test
    fun anUnreachableWebhookWithANetworkStillCounts() = runBlocking {
        HcFixture.awayFromMidnight()
        TestSetup.health(receiver, setOf(STEPS))
        context.appPreferences().setHealthWebhookUrls(listOf(OFF_PHONE + TestSetup.HEALTH_PATH))
        awaitNetwork(true)

        fixture.insert(fixture.steps(100, ago(40), ago(37)))
        assertEquals(HealthSyncResult.Queued(1), TestSetup.syncManager().performSync().getOrThrow())

        assertEquals(1, TestSetup.streak("HEALTH_CONNECT"))
    }

    private fun airplaneMode(on: Boolean) {
        ScreenTimeUse.shell("cmd connectivity airplane-mode " + if (on) "enable" else "disable")
        awaitNetwork(!on)
    }

    private fun awaitNetwork(present: Boolean) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        Await.until(if (present) "a network" else "no network", timeoutMs = 30_000, intervalMs = 200) {
            (connectivity.activeNetwork != null) == present
        }
    }

    private companion object {
        /** The emulator's host; nothing listens on the discard port, so with a network it is refused. */
        const val OFF_PHONE = "http://10.0.2.2:9"
    }
}
