package com.owen282000.lifedashboard

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Serialises [ScreenTimeSyncManager.performSync] across every caller in the process. */
private val SCREEN_TIME_SYNC_LOCK = Mutex()

class ScreenTimeSyncManager(private val context: Context) {

    private val preferencesManager = PreferencesManager(context)
    private val screenTimeManager = ScreenTimeManager(context, preferencesManager)

    suspend fun previewData(): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (!screenTimeManager.hasPermission()) {
                return@withContext Result.failure(Exception("Usage stats permission not granted"))
            }

            val screenTimeResult = screenTimeManager.readScreenTimeData(lookbackDays = 7)
            if (screenTimeResult.isFailure) {
                return@withContext Result.failure(screenTimeResult.exceptionOrNull() ?: Exception("Failed to read screen time data"))
            }

            // The preview shows what a sync sends, so the app filter applies here too.
            val appFilter = preferencesManager.getScreenTimeAppFilter()
            val screenTimeDataList = appFilter.apply(screenTimeResult.getOrThrow())
            if (screenTimeDataList.isEmpty()) {
                return@withContext Result.failure(NoNewDataToPreview())
            }

            val json = Json { prettyPrint = true }
            val payload = buildJsonPayload(
                screenTimeDataList,
                getAppVersion(),
                deviceName(),
                appFilter = appFilter.mode,
                slotsFrom = slotsFrom(screenTimeManager.logicalToday(), preferencesManager.getScreenTimeSlotsDeliveredDay())
            )
            val prettyPayload = json.encodeToString(
                kotlinx.serialization.json.JsonElement.serializer(),
                Json.parseToJsonElement(payload)
            )
            Result.success(prettyPayload)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * One sync at a time per process. The tile, the worker and a manual sync can each start
     * one, and two running together would post the same week twice and take sequence numbers
     * in an order that no longer matches the order the payloads were read; the second simply
     * waits its turn.
     */
    suspend fun performSync(): Result<ScreenTimeSyncResult> = withContext(Dispatchers.IO) {
        SCREEN_TIME_SYNC_LOCK.withLock { performSyncLocked() }
    }

    private suspend fun performSyncLocked(): Result<ScreenTimeSyncResult> {
        try {
            // Deliver any queued payloads from earlier failed syncs first, preserving order.
            PendingDrainer.drain(context)

            val destinations = preferencesManager.getDestinations(LogType.SCREEN_TIME)
            val mqttSettings = preferencesManager.resolvedMqttSettings(MqttSection.SCREEN_TIME)
            val publishToMqtt = mqttSettings.enabled && mqttSettings.host.isNotBlank()

            if (destinations.isEmpty() && !publishToMqtt) {
                return Result.failure(Exception("No webhook URLs configured"))
            }

            if (!screenTimeManager.hasPermission()) {
                return Result.failure(Exception("Usage stats permission not granted"))
            }

            // Read screen time data for the past 7 days
            val screenTimeResult = screenTimeManager.readScreenTimeData(lookbackDays = 7)
            if (screenTimeResult.isFailure) {
                return Result.failure(
                    screenTimeResult.exceptionOrNull() ?: Exception("Failed to read screen time data")
                )
            }

            // The apps the user chose to leave out never leave the phone: not in the payload,
            // not on MQTT (issue #63). The day totals stay real; see ScreenTimeAppFilter.apply.
            val appFilter = preferencesManager.getScreenTimeAppFilter()
            val screenTimeDataList = appFilter.apply(screenTimeResult.getOrThrow())

            // Always sync all 7 days - the backend does upsert so duplicates are fine
            // This ensures we always have complete data even if the app wasn't synced for a while
            if (screenTimeDataList.isEmpty()) {
                return Result.success(ScreenTimeSyncResult.NoData)
            }

            // Calculate total apps synced
            val totalApps = screenTimeDataList.sumOf { it.apps.size }

            // Same broker and Home Assistant device as Health Connect (issue #52). Failures
            // never block the webhook delivery; the outcome shows in the MQTT settings section.
            val mqttResult = if (publishToMqtt) MqttPublisher(context).publishScreenTime(screenTimeDataList) else null

            // MQTT-only setup: nothing to post, nothing to queue. The publish was the delivery,
            // so its outcome is the sync's (MqttSupport.syncFailure).
            if (destinations.isEmpty()) {
                val failure = MqttSupport.syncFailure(hasWebhooks = false, publish = mqttResult, explain = { context.getString(it.messageRes) }) {
                    context.getString(R.string.mqtt_sync_failed, it)
                }
                SyncFailureNotifier.recordResult(context, LogType.SCREEN_TIME, failure == null, FailureReason.of(failure))
                SyncStatusStore.record(context, failure == null, if (failure == null) totalApps else 0, LogType.SCREEN_TIME)
                // Every sync sends the whole week again, so a failed one loses nothing.
                preferencesManager.setScreenTimeLastSyncTimestamp(System.currentTimeMillis())
                if (failure != null) return Result.failure(failure)
                LifetimeStats.recordDelivery(context, totalApps, 0, LogType.SCREEN_TIME)
                return Result.success(ScreenTimeSyncResult.Success(totalApps, screenTimeDataList.size))
            }

            val webhookManager = WebhookManager(
                destinations = destinations,
                context = context,
                dataType = "screen_time",
                recordCount = totalApps,
                logType = LogType.SCREEN_TIME
            )

            // Slots go out from the last day a delivered payload carried, so days without a
            // delivery are not missing at the receiver. That day moves on a delivery only: a
            // queued week is replaced by the next one, so being queued is not enough.
            val slotsToday = screenTimeManager.logicalToday()

            // Taken only when there is a payload to post, from the counter Health Connect
            // payloads use, so the number goes up across everything this install sends.
            val jsonPayload = buildJsonPayload(
                screenTimeDataList,
                getAppVersion(),
                deviceName(),
                sequence = preferencesManager.nextHealthSyncSequence(),
                appFilter = appFilter.mode,
                slotsFrom = slotsFrom(slotsToday, preferencesManager.getScreenTimeSlotsDeliveredDay())
            )

            // Write-ahead, as the health sync does (PendingSyncStore.writeAhead): the week is on
            // disk, out of the drain's sight, before the watermark moves, and the post comes
            // last. Not delivered, also when the worker is stopped mid-post, it joins the outbox
            // in place of the week queued before it; a process that dies in between leaves it
            // for the next drain. The watermark advances regardless of delivery outcome: the
            // outbox guarantees a later delivery. Without a writable outbox the watermark moves
            // only on delivery, and a failure is reported as one, since nothing was queued.
            var committed = false
            val postResult = PendingSyncStore.writeAhead(
                context = context,
                payload = jsonPayload,
                dataType = "screen_time",
                logType = LogType.SCREEN_TIME.name,
                recordCount = totalApps,
                commit = {
                    preferencesManager.setScreenTimeLastSyncTimestamp(System.currentTimeMillis())
                    committed = true
                },
                post = { webhookManager.postData(jsonPayload) }
            )
            SyncFailureNotifier.recordDelivery(context, LogType.SCREEN_TIME, postResult)
            SyncStatusStore.record(context, postResult.isSuccess, if (postResult.isSuccess) totalApps else 0, LogType.SCREEN_TIME)

            if (postResult.isFailure && !committed) {
                val failure = postResult.exceptionOrNull() ?: Exception("Failed to deliver screen time data")
                return Result.failure(
                    ConnectionProblem.plain(failure) { context.getString(R.string.webhook_sync_failed, context.getString(it.messageRes)) }
                )
            }
            if (postResult.isFailure) {
                // Queued either way; a header that cannot be sent is named rather than reported
                // as an unreachable server, as in HealthSyncManager.
                (postResult.exceptionOrNull() as? InvalidHeaderException)?.let { return Result.failure(it) }
                return Result.success(ScreenTimeSyncResult.Queued(totalApps))
            }

            preferencesManager.setScreenTimeSlotsDeliveredDay(slotsToday)

            val outcome = postResult.getOrNull()
            return Result.success(
                ScreenTimeSyncResult.Success(
                    totalApps,
                    screenTimeDataList.size,
                    outcome?.missedUrls.orEmpty().toSet(),
                    outcome?.urlCount ?: 0
                )
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        }
    }

    private fun deviceName() = "${Build.MANUFACTURER} ${Build.MODEL}"

    private fun getAppVersion(): String {
        return try {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            packageInfo.versionName ?: "1.0"
        } catch (e: Exception) {
            "1.0"
        }
    }

    companion object {
        /** How many days carry their slots when nothing was missed: today and yesterday. */
        const val SLOT_DAYS = 2

        /**
         * The oldest day whose slots a payload carries. Always today and yesterday, the days
         * that can still change. Further back as far as [lastDelivered], the newest day a
         * delivered payload carried slots for: that day may not have been over then, and the
         * days after it never went out. Never more than the week a payload holds, and the whole
         * week when nothing was delivered yet (a first sync, or after Send history).
         */
        internal fun slotsFrom(today: LocalDate, lastDelivered: LocalDate?): LocalDate {
            val oldest = today.minusDays(ScreenTimeManager.LOOKBACK_DAYS - 1L)
            val usual = today.minusDays(SLOT_DAYS - 1L)
            return when {
                lastDelivered == null || lastDelivered.isBefore(oldest) -> oldest
                lastDelivered.isBefore(usual) -> lastDelivered
                else -> usual
            }
        }

        /** Minutes with one decimal: whole minutes would lose every short session. */
        private fun slotMinutes(ms: Long): Double = Math.round(ms / 6000.0) / 10.0

        /**
         * The Screen Time payload. Days from [slotsFrom] on carry `slots`, also when empty: an
         * empty list says the day had no use, no list says this payload does not cover it.
         * [sequence] is taken from the counter by the sync that sends;
         * the preview passes null, because taking a number there would leave a gap in the
         * sequence a receiver sees, and looking is not sending. [appFilter] names the mode of the
         * app filter the days went through (ScreenTimeAppFilter.apply), never its packages: the
         * names of the apps someone left out are exactly what should not travel.
         */
        internal fun buildJsonPayload(
            screenTimeDataList: List<ScreenTimeData>,
            appVersion: String,
            device: String,
            sequence: Long? = null,
            appFilter: AppFilterMode = AppFilterMode.ALL,
            timezone: String = ZoneId.systemDefault().id,
            slotsFrom: LocalDate? = null
        ): String {
            val zone = ZoneId.of(timezone)
            val json = buildJsonObject {
                put("timestamp", Instant.now().toString())
                // The zone the days in screen_time were cut in, such as Europe/Amsterdam.
                put("timezone", timezone)
                put("app_version", appVersion)
                put("device", device)
                put("source", "screen_time")
                // Strictly increasing per payload, so an older week that arrives after a newer
                // one, from the outbox or a retry, is recognisable as older: a receiver applies
                // its days only where no newer week wrote them.
                sequence?.let { put("sequence", it) }
                // Only with a filter on, so a receiver knows `apps` is a selection (issue #63).
                appFilter.payloadName?.let { put("app_filter", it) }

                putJsonArray("screen_time") {
                    screenTimeDataList.forEach { dayData ->
                        add(buildJsonObject {
                            put("date", dayData.date.toString())
                            put("total_screen_time_minutes", dayData.totalScreenTimeMs / 60000)
                            // The sum of the apps below once a filter took some out; the total
                            // above stays every app's, so it keeps meaning screen time.
                            dayData.filteredScreenTimeMs?.let { put("filtered_screen_time_minutes", it / 60000) }

                            putJsonArray("apps") {
                                dayData.apps.forEach { app ->
                                    add(buildJsonObject {
                                        put("package", app.packageName)
                                        put("name", app.appName)
                                        put("minutes", app.totalTimeMs / 60000)
                                        put("last_used", app.lastUsed.toString())
                                    })
                                }
                            }

                            if (slotsFrom != null && !dayData.date.isBefore(slotsFrom)) {
                                val slotLength = ScreenTimeSessions.SLOT_MS
                                put("slot_minutes", slotLength / 60000)
                                putJsonArray("slots") {
                                    dayData.slots.forEach { slot ->
                                        // Two apps side by side each count; a slot never holds more than its length.
                                        val minutes = slotMinutes(minOf(slot.totalMs, slotLength))
                                        if (minutes <= 0.0) return@forEach
                                        add(buildJsonObject {
                                            // An instant with the phone's offset, such as 2026-11-19T23:15:00+01:00.
                                            put("start", slot.start.atZone(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
                                            put("minutes", minutes)
                                            putJsonArray("apps") {
                                                slot.apps.forEach { app ->
                                                    val appMinutes = slotMinutes(app.timeMs)
                                                    if (appMinutes > 0.0) {
                                                        add(buildJsonObject {
                                                            put("package", app.packageName)
                                                            put("minutes", appMinutes)
                                                        })
                                                    }
                                                }
                                            }
                                        })
                                    }
                                }
                            }
                        })
                    }
                }
            }

            return json.toString()
        }
    }
}
