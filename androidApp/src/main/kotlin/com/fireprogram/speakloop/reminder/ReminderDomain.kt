package com.fireprogram.speakloop.reminder

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** Non-content, app-private reminder preferences. A bad value is always treated as disabled. */
data class ReminderConfig(val enabled: Boolean = false, val weekdayMask: Int = 0, val minutesOfDay: Int = 0, val version: Int = VERSION) {
    fun isValidEnabled() = enabled && weekdayMask in 1..0x7f && minutesOfDay in 0..1439 && version == VERSION
    companion object { const val VERSION = 1; fun disabled() = ReminderConfig() }
}

fun DayOfWeek.reminderBit(): Int = 1 shl (value - 1)

object ReminderPlanner {
    /** Returns the next local wall-clock occurrence, resolving DST gaps/overlaps through java.time. */
    fun next(day: DayOfWeek, minutesOfDay: Int, now: Instant, zone: ZoneId): Instant {
        require(minutesOfDay in 0..1439)
        val localNow = now.atZone(zone)
        var date: LocalDate = localNow.toLocalDate()
        var candidate = ZonedDateTime.ofLocal(date.atTime(minutesOfDay / 60, minutesOfDay % 60), zone, null)
        while (candidate.dayOfWeek != day || !candidate.toInstant().isAfter(now)) {
            date = date.plusDays(1)
            candidate = ZonedDateTime.ofLocal(date.atTime(minutesOfDay / 60, minutesOfDay % 60), zone, null)
        }
        return candidate.toInstant()
    }
    fun nextAll(config: ReminderConfig, now: Instant, zone: ZoneId): Map<Int, Instant> =
        if (!config.isValidEnabled()) emptyMap() else DayOfWeek.entries.filter { config.weekdayMask and it.reminderBit() != 0 }
            .associate { it.value to next(it, config.minutesOfDay, now, zone) }
}

interface ReminderStore { fun read(): ReminderConfig; fun write(config: ReminderConfig); fun clear() }
interface ReminderAlarmPort { fun cancel(requestCode: Int); fun schedule(requestCode: Int, at: Instant) }
enum class ReminderRestoreResult { ACTIVE, DISABLED, NOTIFICATION_DENIED, FAILED }

/** Always cancels all seven request codes before any new local, inexact one-shot schedule. */
class ReminderScheduler(private val store: ReminderStore, private val alarms: ReminderAlarmPort, private val now: () -> Instant, private val zone: () -> ZoneId, private val notificationsAllowed: () -> Boolean = { true }) {
    private val lock = Any()
    fun restoreOrCancel(): ReminderRestoreResult = synchronized(lock) {
        runCatching {
            val config = store.read()
            if (config.isValidEnabled() && !notificationsAllowed()) { failClosedLocked(config); ReminderRestoreResult.NOTIFICATION_DENIED }
            else { rescheduleLocked(config); if (config.isValidEnabled()) ReminderRestoreResult.ACTIVE else ReminderRestoreResult.DISABLED }
        }.getOrElse { failClosedLocked(); ReminderRestoreResult.FAILED }
    }
    /** Returns false on any AlarmManager/storage failure, so UI never claims that a failed enable succeeded. */
    fun saveAndReschedule(config: ReminderConfig): Boolean = synchronized(lock) { runCatching { store.write(config.takeIf { it.isValidEnabled() } ?: ReminderConfig.disabled()); rescheduleLocked(store.read()) }.getOrElse { failClosedLocked(config); false } }
    fun disable(): Boolean = synchronized(lock) { runCatching { store.write(ReminderConfig.disabled()); cancelAllLocked(); true }.getOrElse { failClosedLocked(); false } }
    /** Validation, notification and next one-shot schedule share one lock; invalid/revoked deliveries never notify. */
    fun onAlarmFired(requestCode: Int, notify: () -> Unit = {}): Boolean = synchronized(lock) {
        runCatching {
            if (requestCode !in 1..7) return@synchronized false
            val config = store.read()
            if (!config.isValidEnabled() || !notificationsAllowed()) { if (!notificationsAllowed()) failClosedLocked(config) else cancelAllLocked(); return@synchronized false }
            val day = DayOfWeek.of(requestCode)
            if (config.weekdayMask and day.reminderBit() == 0) { alarms.cancel(requestCode); return@synchronized false }
            notify()
            alarms.schedule(requestCode, ReminderPlanner.next(day, config.minutesOfDay, now(), zone()))
            true
        }.getOrElse { failClosedLocked(); false }
    }
    fun cancelAll(): Boolean = synchronized(lock) { runCatching { cancelAllLocked(); true }.getOrElse { failClosedLocked(); false } }
    private fun rescheduleLocked(config: ReminderConfig): Boolean { cancelAllLocked(); if (!notificationsAllowed() || !config.isValidEnabled()) return true; ReminderPlanner.nextAll(config, now(), zone()).forEach { (code, at) -> alarms.schedule(code, at) }; return true }
    private fun cancelAllLocked() { (1..7).forEach(alarms::cancel) }
    private fun failClosedLocked(previous: ReminderConfig = ReminderConfig.disabled()) { runCatching { store.write(previous.copy(enabled = false)) }; (1..7).forEach { runCatching { alarms.cancel(it) } } }
}

/** Kept separate from Room so all-data deletion needs no fourth table. */
interface ReminderDataCleaner { suspend fun clearReminderData() }
