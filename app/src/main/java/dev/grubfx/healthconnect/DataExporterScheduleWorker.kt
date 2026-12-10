package dev.grubfx.healthconnect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.gson.Gson
import dev.grubfx.healthconnect.queue.PayloadQueue
import dev.grubfx.healthconnect.queue.QueuePolicy
import io.ktor.client.HttpClient
import io.ktor.client.engine.android.Android
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.edit
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Period
import java.time.ZoneId
import java.time.ZoneOffset

// The client waits for an answer of the server. Without a timeout a server
// that accepts the connection and never answers holds the export forever,
// and the worker of the background is killed by the system without a
// message. The timeout is longer than a normal export needs, so a slow
// server does not fail the export.
val httpClient = HttpClient(Android) {
    install(HttpTimeout) {
        requestTimeoutMillis = 120_000
        connectTimeoutMillis = 30_000
        socketTimeoutMillis = 120_000
    }
}

val LAST_SYNC_TIMESTAMP = longPreferencesKey("last_sync_timestamp")

/**
 * The header the key of the server is sent in.
 *
 * The server reads the same header, see the guard of the endpoint of the
 * export.
 */
const val API_KEY_HEADER = "x-api-key"

/**
 * Separate IDs for the ongoing progress notification and error notifications.
 * Using the same ID would cause the `finally` block that clears the progress
 * notification to immediately wipe out any error notification shown during
 * the export.
 */
private const val NOTIFICATION_ID_PROGRESS = 1
private const val NOTIFICATION_ID_ERROR = 2

const val PROGRESS_MESSAGE = "progress_message"
const val PROGRESS_CURRENT = "progress_current"
const val PROGRESS_TOTAL = "progress_total"
const val OUTPUT_MESSAGE = "output_message"
const val INPUT_FULL_HISTORY = "full_history"

private const val BACKFILL_CHUNK_DAYS = 30L
private const val BACKFILL_MAX_CHUNKS = 120 // ~10 years
private const val BACKFILL_MAX_EMPTY_CHUNKS = 3 // stop after 90 consecutive empty days

// a set of all readable permissions
//
// The list of the record classes comes from the generated registry, so a
// record type that the app reads also has its permission asked for. A
// permission that is missing in the manifest makes the read of that type
// fail, which is why the two lists are kept in one place.
val readonlyHealthConnectPermissions = readRecordClasses.map { recordClass ->
    HealthPermission.getReadPermission(recordClass)
}.toSet()

class DataExporterScheduleWorker(
    appContext: Context, workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {
    private val notificationManager = applicationContext.getSystemService<NotificationManager>()!!
    private val healthConnect = HealthConnectClient.getOrCreate(applicationContext)

    private fun createNotificationChannel(): NotificationChannel {
        val notificationChannel = NotificationChannel(
            "export",
            "Data export",
            NotificationManager.IMPORTANCE_LOW,
        )
        notificationChannel.description = "Shown when Health Connect data is being exported"
        notificationChannel.enableLights(false)
        notificationChannel.enableVibration(false)

        notificationManager.createNotificationChannel(notificationChannel)
        return notificationChannel
    }

    private fun createExceptionNotification(e: Exception): Notification {
        return NotificationCompat.Builder(applicationContext, "export")
            .setContentTitle("Export failed").setContentText("Failed to export Health Connect data")
            .setStyle(NotificationCompat.BigTextStyle().bigText(e.message))
            .setSmallIcon(R.drawable.ic_launcher_foreground).build()
    }

    /**
     * Checks that every permission the export needs is granted.
     *
     * A missing permission is not a partial export but a wrong one. The
     * aggregate call asks for every metric of every record type in one go,
     * so a single missing read permission makes the whole call fail, and
     * the day is silently missing from the database instead of being
     * exported with fewer values. The background permission matters the
     * same way: without it Health Connect reads nothing in the background,
     * so the worker would export empty days.
     *
     * The export therefore stops when a permission is missing. The user
     * grants it in the app, and the next run exports the days that were
     * missed, because the worker walks the days since the last successful
     * sync.
     */
    private suspend fun missingHealthConnectPermissions(
        healthConnect: HealthConnectClient,
    ): Set<String> {
        val granted = healthConnect.permissionController.getGrantedPermissions()
        val missing = readonlyHealthConnectPermissions.filter { it !in granted }.toSet()

        // The background permission is only needed for the worker, because
        // it runs while the app is not in the foreground. It is checked here
        // and not in the list of the record types, because it is not a
        // permission of a record type.
        if (HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND !in granted) {
            Log.d(
                "DataExporterWorker",
                "The permission to read in the background is not granted, " +
                    "the export would return empty days."
            )
            return missing + HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
        }

        return missing
    }

    private fun createProgressNotification(
        message: String,
        current: Int = 0,
        total: Int = 0,
    ): Notification {
        return NotificationCompat.Builder(applicationContext, "export")
            .setContentTitle("Exporting Health Connect data")
            .setContentText(message)
            .setProgress(total, current, total <= 0)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private suspend fun reportProgress(
        message: String,
        current: Int = 0,
        total: Int = 0,
    ) {
        setProgress(
            workDataOf(
                PROGRESS_MESSAGE to message,
                PROGRESS_CURRENT to current,
                PROGRESS_TOTAL to total,
            )
        )
        notificationManager.notify(
            NOTIFICATION_ID_PROGRESS,
            createProgressNotification(message, current, total),
        )
    }

    override suspend fun doWork(): Result {
        Log.d("DataExporterWorker", "doWork() started")
        createNotificationChannel()
        reportProgress("Checking Health Connect permissions…")

        Log.d("DataExporterWorker", "Checking exports prerequisites")
        val missingPermissions = missingHealthConnectPermissions(healthConnect)

        if (missingPermissions.isNotEmpty()) {
            Log.d(
                "DataExporterWorker",
                "Health Connect permissions not granted, missing: $missingPermissions"
            )
            notificationManager.cancel(NOTIFICATION_ID_PROGRESS)
            notificationManager.notify(
                NOTIFICATION_ID_ERROR,
                createExceptionNotification(
                    IllegalStateException(
                        "Health Connect permissions are missing: $missingPermissions"
                    )
                )
            )
            // The failure is not a retry. A retry runs the worker again with
            // the same missing permission, and the user has to grant it in
            // the app first.
            return Result.failure(
                workDataOf(OUTPUT_MESSAGE to "Missing Health Connect permissions")
            )
        }
        Log.d("DataExporterWorker", "Health Connect permissions granted")

        val prefs = applicationContext.dataStore.data.first()
        val exportDestination = prefs[EXPORT_DESTINATION_URI]
        val apiKey = prefs[API_KEY] ?: ""

        if (exportDestination.isNullOrBlank()) {
            Log.d("DataExporterWorker", "Export destination not set")
            notificationManager.cancel(NOTIFICATION_ID_PROGRESS)
            return Result.failure(
                workDataOf(OUTPUT_MESSAGE to "Export destination is not set")
            )
        }
        Log.d("DataExporterWorker", "✅ Export destination set")

        // The notification of the running export is removed in every case.
        // It is a notification that cannot be swiped away, so a path that
        // returns without removing it leaves it on the screen of the user
        // until the app is started by hand.
        val fullHistory = inputData.getBoolean(INPUT_FULL_HISTORY, false)
        try {
            return if (fullHistory) {
                runFullHistoryExport(exportDestination, apiKey)
            } else {
                runExport(prefs, exportDestination, apiKey)
            }
        } finally {
            notificationManager.cancel(NOTIFICATION_ID_PROGRESS)
        }
    }

    /**
     * Reads the days that are not at the server yet and sends them.
     *
     * The notification of the running export is removed by the caller, so
     * the paths that return early do not have to do it themselves.
     */
    private suspend fun runExport(
        prefs: androidx.datastore.preferences.core.Preferences,
        exportDestination: String,
        apiKey: String,
    ): Result {
        val now = System.currentTimeMillis()
        // The last successful sync is the anchor for the history. Every day
        // from that one until today is read, so a day that was missed while
        // the phone was off or the app was not installed is still exported.
        // Without a previous sync there is no history to read, so the export
        // covers the current day only.
        val lastSync = prefs[LAST_SYNC_TIMESTAMP]
        val days = daysToExport(lastSync, now)

        // The destination is stored as a full URL. A bare host:port is
        // still accepted and gets http:// prepended, because that is what
        // older versions of the app stored.
        val url = if (exportDestination.startsWith("http://") ||
            exportDestination.startsWith("https://")
        ) {
            exportDestination
        } else {
            "http://$exportDestination"
        }

        val queue = PayloadQueue(applicationContext)

        // The queued payloads go first. They are the days that the server
        // did not accept, and they carry the values of the day they were
        // built for. Sending them before the new days keeps the order of
        // the dates, which matters because the server upserts the summary
        // per date.
        val flushResult = flushQueue(queue, url, apiKey)
        if (flushResult != null) {
            return flushResult
        }

        // A day that the server holds is not read again. Health Connect
        // returns nothing for a day that is older than its history of
        // thirty days, and the server would write those empty values over
        // the ones it already has. The queue holds the marker of every day
        // the server holds, so the days to read are the ones without one.
        val pendingDays = queue.pendingDays().toSet()
        val deliveredDays = queue.deliveredDays().toSet()
        val today = days.lastOrNull()?.toString()

        // The changes of Health Connect say which records were added or
        // changed since the last run. They cost one call for all the types,
        // instead of one call per type and per day.
        //
        // The changes are not available on the first run, and they are not
        // available when the token expired. Then the days are read the old
        // way, one call per type, which is more expensive but complete.
        val changesReader = ChangesReader(applicationContext)
        val storedToken = changesReader.storedToken()
        val changes = if (storedToken != null) {
            reportProgress("Reading Health Connect changes…")
            changesReader.readChanges(storedToken) { page, daysTouched ->
                reportProgress("Reading changes (page $page, $daysTouched day(s))…")
            }
        } else {
            null
        }

        // A new token is reserved before the export and stored after it. It
        // marks the point in time up to which the export covers, so the
        // records that are written after it show up in the next changes.
        val newToken = if (storedToken == null || changes == null) {
            try {
                changesReader.reserveToken()
            } catch (e: Exception) {
                // Without a token the next run reads the days the old way,
                // which is more expensive but complete.
                Log.e("DataExporterWorker", "Failed to reserve a token", e)
                null
            }
        } else {
            null
        }

        val daysToRead = if (changes != null) {
            // The days the changes touch are read, plus the days the server
            // does not hold yet, plus the current day and the day before
            // it. The last two are always read, because their totals are a
            // running total that grows during the day.
            ChangesPolicy.daysToExport(
                days.map { it.toString() },
                changes.days,
                pendingDays,
                deliveredDays,
                today ?: "",
                today?.let { LocalDate.parse(it).minusDays(1).toString() },
            ).map { LocalDate.parse(it) }
        } else {
            QueuePolicy.daysToExport(
                days.map { it.toString() },
                pendingDays,
                deliveredDays,
                today ?: "",
            ).map { LocalDate.parse(it) }
        }

        if (daysToRead.isEmpty()) {
            Log.d(
                "DataExporterWorker",
                "Every day of ${days.size} is already at the server, nothing to read"
            )
        } else {
            Log.d(
                "DataExporterWorker",
                "Exporting ${daysToRead.size} of ${days.size} day(s), " +
                    "from ${daysToRead.first()} to ${daysToRead.last()}"
            )
        }

        // Every day is sent as its own payload. The server upserts the
        // summary per date, so a day that is sent twice overwrites itself
        // instead of ending up twice in the database.
        for ((index, day) in daysToRead.withIndex()) {
            val step = index + 1
            val total = daysToRead.size
            reportProgress("Reading $day ($step/$total)…", index, total)

            // Where the raw records of this day come from. A day the server
            // holds already comes from the changes, a day the server does
            // not hold yet is read from Health Connect.
            val rawSource = if (changes != null) {
                ChangesPolicy.rawSource(
                    day.toString(),
                    changes.days,
                    deliveredDays,
                )
            } else {
                ChangesPolicy.RawSource.READ
            }

            val payload = buildPayload(day, now, changes, rawSource)
            // The payload is not written to the log. It holds the health
            // data of the user, and the log of an app is readable by
            // everything that has the permission to read it, including the
            // tools that collect them.
            Log.d("DataExporterWorker", "The payload for $day is built.")
            reportProgress("Sending $day ($step/$total)…", index, total)

            try {
                Log.d("DataExporterWorker", "Exporting data to $url")
                val response = httpClient.post(url) {
                    contentType(ContentType.Application.Json)
                    // The server checks the key of the request. Without it
                    // the request is refused with a 401.
                    if (apiKey.isNotBlank()) {
                        header(API_KEY_HEADER, apiKey)
                    }
                    setBody(payload)
                }

                // A rejected payload is a server-side problem, not a transport
                // problem. Retrying it would send the same data again, so the
                // failure is reported and the sync timestamp is not advanced.
                if (!response.status.isSuccess()) {
                    Log.e("DataExporterWorker", "Export rejected with ${response.status}")
                    // The payload is kept, so the day is not lost when the
                    // server comes back.
                    queue.enqueue(day.toString(), payload, now)
                    notificationManager.notify(
                        NOTIFICATION_ID_ERROR,
                        createExceptionNotification(
                            IllegalStateException("Server rejected the payload: ${response.status}")
                        )
                    )
                    // A status of 5xx is a problem of the server, not of the
                    // payload: the server is busy, overloaded or in the
                    // middle of something else. The same payload would be
                    // accepted later, so the run is retried with the backoff
                    // that WorkManager applies.
                    //
                    // A status of 4xx is a problem of the payload. The same
                    // payload would be rejected again, so the run fails and
                    // the day waits for a later run, until the payload is
                    // dropped from the queue by hand.
                    return if (response.status.value >= 500) {
                        Log.e("DataExporterWorker", "The server failed, the export is retried.")
                        Result.retry()
                    } else {
                        Log.e("DataExporterWorker", "The payload was rejected, the export is not retried.")
                        Result.failure(
                            workDataOf(OUTPUT_MESSAGE to "Server rejected $day (${response.status.value})")
                        )
                    }
                }

                // The server holds the day now, so the day is marked. The
                // marker is what says that the records of that day can come
                // from the changes of Health Connect, instead of being read
                // again with one call per type.
                queue.markDeliveredIfAbsent(day.toString(), now)
            } catch (e: Exception) {
                Log.e("DataExporterWorker", "Failed to export data", e)

                // The payload is kept, so the day survives a server that is
                // unreachable. Without the queue the day would be lost,
                // because the sync timestamp is not advanced and the day
                // would be read again, but with the values of a later day.
                queue.enqueue(day.toString(), payload, now)
                notificationManager.notify(NOTIFICATION_ID_ERROR, createExceptionNotification(e))
                // A transport failure is worth another attempt. Returning retry()
                // is what makes WorkManager apply the configured backoff.
                return Result.retry()
            }
        }

        // The timestamp is the anchor of the history. It is advanced only
        // when the queue holds no day that the server does not have yet.
        // Otherwise the days that are still waiting would fall out of the
        // window the export walks, and they would exist nowhere else:
        // Health Connect keeps thirty days of history, so a queued day
        // that is older than that can never be read again.
        val stillWaiting = queue.pendingDays()
        if (stillWaiting.isEmpty()) {
            applicationContext.dataStore.edit { it[LAST_SYNC_TIMESTAMP] = now }

            // The token is stored now, because everything up to it is at the
            // server. The token of the changes is not the token of the
            // export: it marks the point in time up to which the changes
            // were read, so the records that are written after it show up
            // in the next run.
            if (newToken != null) {
                changesReader.storeToken(newToken)
                Log.d("DataExporterWorker", "The token of the changes was stored")
            } else if (changes != null) {
                changesReader.storeToken(changes.nextToken)
                Log.d("DataExporterWorker", "The token of the changes was advanced")
            }
        } else {
            Log.d(
                "DataExporterWorker",
                "The timestamp stays at the last sync, ${stillWaiting.size} " +
                    "day(s) are still waiting for the server"
            )
        }

        notificationManager.cancel(NOTIFICATION_ID_ERROR)
        val summary = if (daysToRead.isEmpty()) {
            "Up to date — nothing new to export"
        } else {
            "Exported ${daysToRead.size} day(s)"
        }
        return Result.success(workDataOf(OUTPUT_MESSAGE to summary))
    }

    /**
     * Sends the queued payloads to the server.
     *
     * A payload that the server accepts becomes a marker. The marker says
     * that the server holds this day, so the day is not read again from
     * Health Connect, which would return nothing for a day that is older
     * than its history of thirty days, and the server would write those
     * empty values over the ones it already has. The payload itself is
     * dropped, because the server holds it now.
     *
     * A payload that the server rejects stays in the queue, because the
     * server may not understand it yet, and a newer version of the app
     * may send it in a shape the server accepts.
     *
     * A transport failure stops the flush and returns a retry. The entries
     * stay in the queue, so nothing is lost.
     *
     * The result is null when the queue is empty or when every entry was
     * sent. The caller sends the new days then.
     */
    private suspend fun flushQueue(
        queue: PayloadQueue,
        url: String,
        apiKey: String,
    ): Result? {
        val queued = queue.pending()
        if (queued.isEmpty()) {
            return null
        }

        Log.d("DataExporterWorker", "Sending ${queued.size} queued payload(s)")
        for ((index, entry) in queued.withIndex()) {
            reportProgress(
                "Sending queued ${entry.day} (${index + 1}/${queued.size})…",
                index,
                queued.size,
            )
            try {
                val response = httpClient.post(url) {
                    contentType(ContentType.Application.Json)
                    if (apiKey.isNotBlank()) {
                        header(API_KEY_HEADER, apiKey)
                    }
                    setBody(entry.payload)
                }

                if (!response.status.isSuccess()) {
                    Log.e(
                        "DataExporterWorker",
                        "The queued payload of ${entry.day} was rejected with " +
                            "${response.status}"
                    )
                    // The entry stays in the queue. The server may not
                    // understand the payload yet.
                    //
                    // A status of 5xx is a problem of the server and not of
                    // the payload, so the flush is stopped and the run is
                    // retried. The entries that come after the one that
                    // failed wait for the next attempt.
                    if (response.status.value >= 500) {
                        Log.e("DataExporterWorker", "The server failed, the flush is retried.")
                        return Result.retry()
                    }
                    return null
                }

                queue.markDelivered(entry.day)
                Log.d("DataExporterWorker", "The queued payload of ${entry.day} was sent")
            } catch (e: Exception) {
                Log.e("DataExporterWorker", "Failed to send the queued payload", e)

                notificationManager.notify(NOTIFICATION_ID_ERROR, createExceptionNotification(e))
                // The transport is the problem, not the payload. The
                // entries stay in the queue and the run is worth another
                // attempt.
                return Result.retry()
            }
        }

        return null
    }

    /**
     * The local days that have to be exported, from the oldest to the newest.
     *
     * The list starts at the day of the last successful sync, because the
     * totals of that day are a running total over the whole day and may have
     * grown since the last export. It ends with the current day.
     *
     * The day is read with `atZone` and not with `LocalDate.ofInstant`,
     * because `ofInstant` was added in API 34 and the app supports API 33.
     * Both give the same day, because the zone is the same in both.
     */
    private fun daysToExport(lastSync: Long?, now: Long): List<LocalDate> {
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val first = if (lastSync == null) {
            today
        } else {
            Instant.ofEpochMilli(lastSync).atZone(zone).toLocalDate()
        }
        return generateSequence(first) { it.plusDays(1) }
            .takeWhile { !it.isAfter(today) }
            .toList()
    }

    /**
     * Aggregates the totals of a single local day and builds the payload for
     * it.
     *
     * The totals are aggregated over the whole local day, not just the sync
     * window. The window only covers the new records, so its totals would be
     * a partial day and a second sync would overwrite the first one with an
     * even smaller slice. Aggregating the full day makes the value a running
     * total, and the server upserts it per date.
     *
     * Every metric that Health Connect can aggregate is requested in a
     * single call. The API has a daily limit on the number of calls, and the
     * limit in the background is stricter than the one in the foreground, so
     * one call for all metrics is the only way to stay inside the quota
     * while the worker walks the days of the history.
     *
     * The record types that Health Connect cannot aggregate come from the
     * changes, when the day is at the server already. That is one call for
     * all of them instead of one call per type.
     *
     * A day the server does not hold yet is read the old way, one call per
     * type. The changes only carry the records that were written after the
     * token, and the records of that day that were written before the token
     * would be lost.
     *
     * @param changes the changes since the last run, or null when they are
     *   not available and the records have to be read the old way.
     * @param rawSource where the raw records of this day come from.
     */
    private suspend fun buildPayload(
        day: LocalDate,
        now: Long,
        changes: ChangedRecords?,
        rawSource: ChangesPolicy.RawSource,
    ): String {
        val zone = ZoneId.systemDefault()
        val startOfDay = day.atStartOfDay(zone).toInstant().toEpochMilli()
        // The end of the day is exclusive, so the records at midnight belong
        // to the next day and are not counted twice.
        val endOfDay = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        // For the current day the export stops now, there is nothing in the
        // future to read.
        val end = minOf(endOfDay, now)

        // The timestamp of the point that holds the totals of the day. It is
        // the midnight of the day in UTC, because the server writes the daily
        // summary at that moment. The point of a day is identified by its
        // measurement, its tags and its timestamp, so the aggregated values
        // of the day have to use the same timestamp. With the local midnight
        // they would be a second point of the same day, and the values of
        // the day would be spread over two points.
        val timestampOfDay = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

        val timeRangeFilter = TimeRangeFilter.Companion.between(
            Instant.ofEpochMilli(startOfDay),
            Instant.ofEpochMilli(end)
        )

        Log.d("DataExporterWorker", "Fetching health data from $startOfDay to $end")

        val healthDataAggregate = healthConnect.aggregate(
            AggregateRequest(
                metrics = aggregateRecordSpecs.flatMap { spec -> spec.metrics }.map { it.metric }
                    .toSet(),
                timeRangeFilter = timeRangeFilter,
            )
        )
        // The values of the aggregate are not written to the log. They are
        // the health data of the user.
        Log.d(
            "DataExporterWorker",
            "The aggregate was read for ${aggregateRecordSpecs.size} record type(s).",
        )

        // Every record type becomes one entry with the aggregated values as
        // its fields. The daily summary keeps the four totals the server
        // knows about, so both payload shapes stay in use.
        val metrics = aggregateRecordSpecs.mapNotNull { spec ->
            val values = spec.metrics
                .mapNotNull { metricSpec ->
                    val result = healthDataAggregate[metricSpec.metric] ?: return@mapNotNull null
                    val value = metricSpec.read(result)
                    // A metric that is not available produces a zero, which
                    // would be a value the user never measured. The field is
                    // left out instead, so the database shows what was
                    // actually recorded.
                    if (value == 0.0) null else metricSpec.name to value
                }
                .toMap()

            if (values.isEmpty()) {
                null
            } else {
                mapOf(
                    "metric" to spec.type,
                    "record_id" to day.toString(),
                    "time" to timestampOfDay,
                    "values" to values,
                )
            }
        }
        Log.d("DataExporterWorker", "The metrics hold ${metrics.size} entry/entries.")

        // The record types without an aggregate are read as raw records. Each
        // of them becomes an entry of its own, so a day with several
        // measurements keeps all of them.
        val rawMetrics = when (rawSource) {
            ChangesPolicy.RawSource.CHANGES -> changedRawMetrics(day, changes)
            ChangesPolicy.RawSource.READ -> readRawMetrics(day, timeRangeFilter)
            ChangesPolicy.RawSource.NONE -> emptyList()
        }
        Log.d("DataExporterWorker", "The raw metrics hold ${rawMetrics.size} entry/entries.")

        // The daily summary keeps the totals the server writes to its own
        // measurement, so the existing dashboard data stays the same.
        val jsonValues = HashMap<String, Number>()
        jsonValues["steps"] = healthDataAggregate[StepsRecord.COUNT_TOTAL] ?: 0
        jsonValues["active_calories"] =
            healthDataAggregate[ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL]?.inKilocalories
                ?: 0
        jsonValues["total_calories"] =
            healthDataAggregate[TotalCaloriesBurnedRecord.ENERGY_TOTAL]?.inKilocalories ?: 0
        jsonValues["sleep_duration_seconds"] =
            healthDataAggregate[SleepSessionRecord.SLEEP_DURATION_TOTAL]?.seconds ?: 0

        return Gson().toJson(mapOf(
            // Identifies the phone the data came from. The model alone is
            // not unique across identical phones, so the manufacturer is
            // combined with it. The value is stable for the lifetime of the
            // install, which is what the server needs to keep one series per
            // device.
            "device_id" to "${Build.MANUFACTURER}-${Build.MODEL}".lowercase(),
            "time" to now,
            // The local day the totals belong to. The server would otherwise
            // derive the date from `time` in UTC, which is the wrong day for
            // most timezones.
            "date" to day.toString(),
            "data" to jsonValues,
            // The aggregated values of every record type that supports
            // aggregation. The server writes them into one measurement per
            // record type.
            "metrics" to metrics + rawMetrics,
        ))
    }

    /**
     * Reads the record types that Health Connect cannot aggregate.
     *
     * The API reads a single type per call, so every type costs one call.
     * The types that have no record in the day are skipped, because a type
     * without a record would cost a call for nothing.
     *
     * The records of a type are read page by page. The API answers with a
     * token while there are more records, and the token is empty string
     * instead of null on some versions of Health Connect, so it is checked
     * with isNullOrEmpty.
     *
     * This is the way that spends a call per type. The changes of Health
     * Connect cost one call for all of them, so this is only used when the
     * changes are not available.
     */
    @Suppress("UNCHECKED_CAST")
    private suspend fun readRawMetrics(
        day: LocalDate,
        timeRangeFilter: TimeRangeFilter,
    ): List<Map<String, Any>> {
        val entries = mutableListOf<Map<String, Any>>()

        for (spec in rawRecordSpecs) {
            try {
                var pageToken: String? = null
                do {
                    val response = healthConnect.readRecords(
                        ReadRecordsRequest(
                            recordType = spec.recordClass as kotlin.reflect.KClass<Record>,
                            timeRangeFilter = timeRangeFilter,
                            pageToken = pageToken,
                        )
                    )
                    pageToken = response.pageToken
                    Log.d(
                        "DataExporterWorker",
                        "Read ${response.records.size} record(s) of ${spec.type}",
                    )

                    for (record in response.records) {
                        val values = spec.fields
                            .mapNotNull { field ->
                                val value = field.read(fieldValue(record, field))
                                if (value == 0.0) null else field.name to value
                            }
                            .toMap()

                        if (values.isNotEmpty()) {
                            // The identity of the record is the id that
                            // Health Connect assigned to it. The time alone
                            // is not enough: a type can hold several records
                            // with the same time, and they would overwrite
                            // each other in the server, because the server
                            // uses the record id and the time as the key of
                            // the measurement.
                            val time = recordTime(record)
                            entries.add(
                                mapOf(
                                    "metric" to spec.type,
                                    "record_id" to recordId(spec.type, record, time),
                                    "time" to time,
                                    "values" to values,
                                ),
                            )
                        }
                    }
                } while (!pageToken.isNullOrEmpty())
            } catch (e: SecurityException) {
                // The permission for this type was not granted. The rest of
                // the export is not affected by it.
                Log.w("DataExporterWorker", "No permission for ${spec.type}: ${e.message}")
            } catch (e: Exception) {
                // A type that fails to read does not fail the whole export.
                // The other types still hold their values.
                Log.e("DataExporterWorker", "Failed to read ${spec.type}", e)
            }
        }

        return entries
    }

    /**
     * Builds the entries of the record types that Health Connect cannot
     * aggregate, out of the changes.
     *
     * The changes hold the records that were added or changed since the
     * last call, for every type at once. That is one call for all the types
     * instead of one call per type.
     *
     * Only the records of the day that is built are used. A change of a
     * record of another day belongs to that day, and that day is built on
     * its own.
     */
    private fun changedRawMetrics(
        day: LocalDate,
        changes: ChangedRecords?,
    ): List<Map<String, Any>> {
        if (changes == null) {
            // Without changes the records are read the old way, one call per
            // type.
            return emptyList()
        }

        val records = changes.byDay[day.toString()].orEmpty()
        val entries = mutableListOf<Map<String, Any>>()

        for (record in records) {
            val spec = rawRecordSpecs.firstOrNull { spec ->
                spec.recordClass.isInstance(record)
            } ?: continue

            val values = spec.fields
                .mapNotNull { field ->
                    val value = field.read(fieldValue(record, field))
                    if (value == 0.0) null else field.name to value
                }
                .toMap()

            if (values.isNotEmpty()) {
                val time = recordTime(record)
                entries.add(
                    mapOf(
                        "metric" to spec.type,
                        "record_id" to recordId(spec.type, record, time),
                        "time" to time,
                        "values" to values,
                    ),
                )
            }
        }

        Log.d(
            "DataExporterWorker",
            "The changes hold ${entries.size} record(s) of $day",
        )

        return entries
    }

    /**
     * Reads the value of a field out of a record.
     *
     * The registry names the fields of a type, but the records are read as
     * the base type, so the value is looked up by its name. The name of the
     * property in the record is not the name the field is written to, so the
     * registry keeps both.
     */
    private fun fieldValue(record: Record, field: RawFieldSpec): Any? =
        record.javaClass.methods
            .firstOrNull { it.name == "get${field.property.replaceFirstChar { it.uppercase() }}" }
            ?.invoke(record)

    /**
     * Walks backwards through Health Connect history in 30-day chunks and
     * exports every day that has data and is not yet marked as delivered.
     *
     * Uses `aggregateGroupByPeriod(Period.ofDays(1))` (1 API call per 30 days)
     * and chunked `readRecords()` for raw record types (at most 11 calls per
     * 30 days) to stay well within Health Connect's rate limit. Already
     * delivered days are skipped so a paused or interrupted backfill resumes
     * cleanly on the next tap.
     */
    private suspend fun runFullHistoryExport(
        exportDestination: String,
        apiKey: String,
    ): Result {
        val granted = healthConnect.permissionController.getGrantedPermissions()
        if (HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY !in granted) {
            val msg = "History permission (READ_HEALTH_DATA_HISTORY) is not granted"
            notificationManager.notify(
                NOTIFICATION_ID_ERROR,
                createExceptionNotification(IllegalStateException(msg)),
            )
            return Result.failure(workDataOf(OUTPUT_MESSAGE to msg))
        }

        val url = if (exportDestination.startsWith("http://") ||
            exportDestination.startsWith("https://")
        ) {
            exportDestination
        } else {
            "http://$exportDestination"
        }

        val queue = PayloadQueue(applicationContext)
        val flushResult = flushQueue(queue, url, apiKey)
        if (flushResult != null) {
            return flushResult
        }

        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val deliveredDays = queue.deliveredDays().toMutableSet()
        val allAggregateMetrics = aggregateRecordSpecs
            .flatMap { spec -> spec.metrics }
            .map { it.metric }
            .toSet()

        var chunkEndInclusive = today
        var emptyChunks = 0
        var exportedDays = 0

        for (chunkIndex in 0 until BACKFILL_MAX_CHUNKS) {
            val chunkStart = chunkEndInclusive.minusDays(BACKFILL_CHUNK_DAYS - 1)
            val daysInChunk = generateSequence(chunkStart) { it.plusDays(1) }
                .takeWhile { !it.isAfter(chunkEndInclusive) }
                .toList()

            val daysToProcess = daysInChunk.filter { day ->
                day == today || day.toString() !in deliveredDays
            }

            if (daysToProcess.isEmpty()) {
                // Every day in this 30-day window is already delivered.
                emptyChunks = 0
                chunkEndInclusive = chunkStart.minusDays(1)
                continue
            }

            reportProgress(
                "Backfill: reading $chunkStart .. $chunkEndInclusive ($exportedDays exported)…",
            )

            val aggEndLocal = if (chunkEndInclusive == today) {
                LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone)
            } else {
                chunkEndInclusive.plusDays(1).atStartOfDay()
            }

            val bucketsByDay: Map<LocalDate, AggregationResult> = try {
                healthConnect.aggregateGroupByPeriod(
                    AggregateGroupByPeriodRequest(
                        metrics = allAggregateMetrics,
                        timeRangeFilter = TimeRangeFilter.between(
                            chunkStart.atStartOfDay(),
                            aggEndLocal,
                        ),
                        timeRangeSlicer = Period.ofDays(1),
                    )
                ).associate { it.startTime.toLocalDate() to it.result }
            } catch (e: Exception) {
                if (isQuotaException(e)) {
                    val msg = "Backfill paused (Health Connect quota) — exported $exportedDays day(s) down to $chunkEndInclusive. Tap again later to resume."
                    Log.w("DataExporterWorker", msg, e)
                    return Result.success(workDataOf(OUTPUT_MESSAGE to msg))
                }
                Log.e("DataExporterWorker", "Backfill aggregate failed for $chunkStart..$chunkEndInclusive", e)
                notificationManager.notify(NOTIFICATION_ID_ERROR, createExceptionNotification(e))
                return Result.retry()
            }

            val rawRangeStart = chunkStart.atStartOfDay(zone).toInstant()
            val rawRangeEnd = if (chunkEndInclusive == today) {
                Instant.ofEpochMilli(now)
            } else {
                chunkEndInclusive.plusDays(1).atStartOfDay(zone).toInstant()
            }

            val rawByDay: Map<String, List<Map<String, Any>>> = try {
                readRawMetricsByDay(TimeRangeFilter.between(rawRangeStart, rawRangeEnd))
            } catch (e: Exception) {
                if (isQuotaException(e)) {
                    val msg = "Backfill paused (Health Connect quota) — exported $exportedDays day(s) down to $chunkEndInclusive. Tap again later to resume."
                    Log.w("DataExporterWorker", msg, e)
                    return Result.success(workDataOf(OUTPUT_MESSAGE to msg))
                }
                throw e
            }

            var chunkHasAnyData = false

            for ((idx, day) in daysToProcess.withIndex()) {
                val aggregate = bucketsByDay[day]
                val timestampOfDay = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                val metrics = if (aggregate != null) {
                    buildAggregateMetricEntries(day, timestampOfDay, aggregate)
                } else {
                    emptyList()
                }
                val rawMetrics = rawByDay[day.toString()].orEmpty()
                val jsonValues = buildDailySummaryValues(aggregate)

                val hasDailyValues = (jsonValues["steps"]?.toLong() ?: 0L) > 0L ||
                    (jsonValues["active_calories"]?.toDouble() ?: 0.0) > 0.0 ||
                    (jsonValues["total_calories"]?.toDouble() ?: 0.0) > 0.0 ||
                    (jsonValues["sleep_duration_seconds"]?.toLong() ?: 0L) > 0L

                if (metrics.isEmpty() && rawMetrics.isEmpty() && !hasDailyValues) {
                    continue
                }

                chunkHasAnyData = true
                reportProgress(
                    "Backfill: sending $day ($exportedDays exported)…",
                    idx,
                    daysToProcess.size,
                )

                val payload = Gson().toJson(
                    mapOf(
                        "device_id" to "${Build.MANUFACTURER}-${Build.MODEL}".lowercase(),
                        "time" to now,
                        "date" to day.toString(),
                        "data" to jsonValues,
                        "metrics" to metrics + rawMetrics,
                    )
                )

                try {
                    val response = httpClient.post(url) {
                        contentType(ContentType.Application.Json)
                        if (apiKey.isNotBlank()) {
                            header(API_KEY_HEADER, apiKey)
                        }
                        setBody(payload)
                    }

                    if (!response.status.isSuccess()) {
                        Log.e("DataExporterWorker", "Backfill rejected for $day with ${response.status}")
                        notificationManager.notify(
                            NOTIFICATION_ID_ERROR,
                            createExceptionNotification(
                                IllegalStateException("Server rejected $day: ${response.status}")
                            ),
                        )
                        return if (response.status.value >= 500) {
                            Result.retry()
                        } else {
                            Result.failure(
                                workDataOf(OUTPUT_MESSAGE to "Server rejected $day (${response.status.value})")
                            )
                        }
                    }

                    queue.markDeliveredIfAbsent(day.toString(), now)
                    deliveredDays.add(day.toString())
                    exportedDays++
                } catch (e: Exception) {
                    Log.e("DataExporterWorker", "Backfill transport error on $day", e)
                    notificationManager.notify(NOTIFICATION_ID_ERROR, createExceptionNotification(e))
                    return Result.retry()
                }
            }

            if (chunkHasAnyData) {
                emptyChunks = 0
            } else {
                emptyChunks++
                if (emptyChunks >= BACKFILL_MAX_EMPTY_CHUNKS) {
                    Log.d(
                        "DataExporterWorker",
                        "Backfill reached $emptyChunks consecutive empty 30-day chunks at $chunkStart; stopping.",
                    )
                    break
                }
            }

            chunkEndInclusive = chunkStart.minusDays(1)
        }

        // Advance last sync timestamp so subsequent regular runs stay in sync.
        applicationContext.dataStore.edit { it[LAST_SYNC_TIMESTAMP] = now }
        notificationManager.cancel(NOTIFICATION_ID_ERROR)
        val summary = "Full history export complete: $exportedDays day(s) exported"
        Log.d("DataExporterWorker", summary)
        return Result.success(workDataOf(OUTPUT_MESSAGE to summary))
    }

    private fun buildAggregateMetricEntries(
        day: LocalDate,
        timestampOfDay: Long,
        healthDataAggregate: AggregationResult,
    ): List<Map<String, Any>> = aggregateRecordSpecs.mapNotNull { spec ->
        val values = spec.metrics
            .mapNotNull { metricSpec ->
                val result = healthDataAggregate[metricSpec.metric] ?: return@mapNotNull null
                val value = metricSpec.read(result)
                if (value == 0.0) null else metricSpec.name to value
            }
            .toMap()

        if (values.isEmpty()) {
            null
        } else {
            mapOf(
                "metric" to spec.type,
                "record_id" to day.toString(),
                "time" to timestampOfDay,
                "values" to values,
            )
        }
    }

    private fun buildDailySummaryValues(
        healthDataAggregate: AggregationResult?,
    ): HashMap<String, Number> {
        val jsonValues = HashMap<String, Number>()
        jsonValues["steps"] = healthDataAggregate?.get(StepsRecord.COUNT_TOTAL) ?: 0
        jsonValues["active_calories"] =
            healthDataAggregate?.get(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL)?.inKilocalories
                ?: 0
        jsonValues["total_calories"] =
            healthDataAggregate?.get(TotalCaloriesBurnedRecord.ENERGY_TOTAL)?.inKilocalories ?: 0
        jsonValues["sleep_duration_seconds"] =
            healthDataAggregate?.get(SleepSessionRecord.SLEEP_DURATION_TOTAL)?.seconds ?: 0
        return jsonValues
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun readRawMetricsByDay(
        timeRangeFilter: TimeRangeFilter,
    ): Map<String, List<Map<String, Any>>> {
        val byDay = mutableMapOf<String, MutableList<Map<String, Any>>>()

        for (spec in rawRecordSpecs) {
            try {
                var pageToken: String? = null
                do {
                    val response = healthConnect.readRecords(
                        ReadRecordsRequest(
                            recordType = spec.recordClass as kotlin.reflect.KClass<Record>,
                            timeRangeFilter = timeRangeFilter,
                            pageToken = pageToken,
                        )
                    )
                    pageToken = response.pageToken

                    for (record in response.records) {
                        val values = spec.fields
                            .mapNotNull { field ->
                                val value = field.read(fieldValue(record, field))
                                if (value == 0.0) null else field.name to value
                            }
                            .toMap()

                        if (values.isNotEmpty()) {
                            val time = recordTime(record)
                            val day = recordDay(record)
                            byDay.getOrPut(day) { mutableListOf() }.add(
                                mapOf(
                                    "metric" to spec.type,
                                    "record_id" to recordId(spec.type, record, time),
                                    "time" to time,
                                    "values" to values,
                                ),
                            )
                        }
                    }
                } while (!pageToken.isNullOrEmpty())
            } catch (e: SecurityException) {
                Log.w("DataExporterWorker", "No permission for ${spec.type}: ${e.message}")
            } catch (e: Exception) {
                if (isQuotaException(e)) {
                    throw e
                }
                Log.e("DataExporterWorker", "Failed to read ${spec.type}", e)
            }
        }

        return byDay
    }

    private fun isQuotaException(e: Exception): Boolean {
        val msg = e.message?.lowercase().orEmpty()
        return msg.contains("quota") || msg.contains("rate limit")
    }
}
