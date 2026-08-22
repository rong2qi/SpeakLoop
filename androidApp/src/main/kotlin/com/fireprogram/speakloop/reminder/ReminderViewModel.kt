package com.fireprogram.speakloop.reminder

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.DayOfWeek

data class ReminderSettingsState(val config: ReminderConfig, val notificationDenied: Boolean = false, val configurationInvalid: Boolean = false, val schedulingFailed: Boolean = false)

/** No session gateway is injected: reminder settings are deliberately local-only. */
class ReminderViewModel(private val store: ReminderStore, private val scheduler: ReminderScheduler) : ViewModel() {
    private val _state = MutableStateFlow(ReminderSettingsState(store.read()))
    val state: StateFlow<ReminderSettingsState> = _state.asStateFlow()
    /** Called on foreground entry, including after a notification permission was revoked in system settings. */
    fun refresh() { when (scheduler.restoreOrCancel()) {
        ReminderRestoreResult.ACTIVE, ReminderRestoreResult.DISABLED -> _state.value = ReminderSettingsState(store.read())
        ReminderRestoreResult.NOTIFICATION_DENIED -> _state.value = ReminderSettingsState(store.read().copy(enabled = false), notificationDenied = true)
        ReminderRestoreResult.FAILED -> _state.value = ReminderSettingsState(ReminderConfig.disabled(), schedulingFailed = true)
    } }
    fun setDay(day: DayOfWeek, selected: Boolean) { val c = _state.value.config; if (c.enabled) scheduler.disable(); val mask = if (selected) c.weekdayMask or day.reminderBit() else c.weekdayMask and day.reminderBit().inv(); _state.value = _state.value.copy(config = c.copy(weekdayMask = mask, enabled = false), notificationDenied = false, configurationInvalid = false, schedulingFailed = false) }
    fun setTime(hour: Int, minute: Int) { if (hour !in 0..23 || minute !in 0..59) return; val c=_state.value.config; if(c.enabled) scheduler.disable(); _state.value = _state.value.copy(config = c.copy(minutesOfDay = hour * 60 + minute, enabled = false), notificationDenied = false, configurationInvalid = false, schedulingFailed = false) }
    /** Permission is considered only at the explicit enable click. Denial never blocks practice. */
    fun enable(notificationGranted: Boolean) {
        val c = _state.value.config.copy(enabled = true, version = ReminderConfig.VERSION)
        if (!notificationGranted) { _state.value = _state.value.copy(config = c.copy(enabled = false), notificationDenied = true, configurationInvalid = false, schedulingFailed = false); return }
        if (!c.isValidEnabled()) { _state.value = _state.value.copy(config = c.copy(enabled = false), notificationDenied = false, configurationInvalid = true, schedulingFailed = false); return }
        if (!scheduler.saveAndReschedule(c)) { _state.value = _state.value.copy(config = c.copy(enabled = false), schedulingFailed = true); return }; _state.value = ReminderSettingsState(store.read())
    }
    fun disable() { if (!scheduler.disable()) _state.value = _state.value.copy(config = _state.value.config.copy(enabled = false), schedulingFailed = true) else _state.value = ReminderSettingsState(store.read()) }
}
