package dev.grubfx.healthconnect

import androidx.health.connect.client.records.Record
import java.lang.reflect.Method
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

private val timeMethodCache = ConcurrentHashMap<Class<*>, Method>()

/**
 * The time of a record in milliseconds since the epoch.
 *
 * `InstantaneousRecord` and `IntervalRecord` are internal in the Health Connect
 * SDK, so the timestamp getter (`getTime` or `getStartTime`) is looked up once
 * per concrete record class and cached for fast repeated access during
 * changelog pagination.
 */
fun recordTime(record: Record): Long {
    val clazz = record.javaClass
    val method = timeMethodCache.computeIfAbsent(clazz) { c ->
        c.methods.firstOrNull { it.name == "getTime" && it.parameterCount == 0 }
            ?: c.methods.firstOrNull { it.name == "getStartTime" && it.parameterCount == 0 }
            ?: Record::class.java.methods.first() // sentinel fallback (never returns Instant)
    }
    val instant = method.invoke(record) as? Instant
    return instant?.toEpochMilli() ?: 0L
}

/**
 * The local day of a record, as the server knows the days.
 *
 * The day is the day of the start of the record, because a record that
 * spans midnight belongs to the day it starts in. The day is the local day
 * and not the day in UTC, because the export covers the local days and the
 * server writes them under the same name.
 *
 * The reader of the changes and the export have to agree about the day of a
 * record, because the changes are sorted by day and the export asks for
 * the records of a day by its name.
 */
fun recordDay(record: Record): String =
    Instant.ofEpochMilli(recordTime(record))
        .atZone(ZoneId.systemDefault())
        .toLocalDate()
        .toString()

/**
 * Builds the identity of a record for the server.
 *
 * Health Connect assigns a unique id to every record when it is written.
 * That id survives a reinstall of the writing app and is stable for the
 * lifetime of the record, so it is used as the identity. A record without
 * an id falls back to the time of the record, which is unique as long as
 * the type holds no two records with the same time.
 */
fun recordId(type: String, record: Record, time: Long): String {
    val id = record.metadata.id
    return if (id.isNotEmpty()) "$type-$id" else "$type-$time"
}
