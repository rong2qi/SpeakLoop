package com.fireprogram.speakloop.reminder

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.getSystemService
import com.fireprogram.speakloop.MainActivity
import com.fireprogram.speakloop.SpeakLoopApplication
import java.time.Instant
import java.time.ZoneId

class SharedPreferencesReminderStore(context: Context) : ReminderStore {
    private val prefs = context.getSharedPreferences("local-reminder-v1", Context.MODE_PRIVATE)
    override fun read(): ReminderConfig {
        val value = runCatching { ReminderConfig(prefs.getBoolean("enabled", false), prefs.getInt("days", 0), prefs.getInt("minutes", 0), prefs.getInt("version", ReminderConfig.VERSION)) }.getOrElse { clearToDisabled(); return ReminderConfig.disabled() }
        return if (!value.enabled || value.isValidEnabled()) value else { clearToDisabled(); ReminderConfig.disabled() }
    }
    override fun write(config: ReminderConfig) { check(prefs.edit().putBoolean("enabled", config.enabled).putInt("days", config.weekdayMask).putInt("minutes", config.minutesOfDay).putInt("version", config.version).commit()) }
    /** Delete-all must not clear its retry marker until this durable preference clear succeeds. */
    override fun clear() { check(prefs.edit().clear().commit()) }
    private fun clearToDisabled() { check(prefs.edit().clear().putBoolean("enabled", false).putInt("days", 0).putInt("minutes", 0).putInt("version", ReminderConfig.VERSION).commit()) }
}

class AndroidReminderAlarmPort(private val context: Context) : ReminderAlarmPort {
    private val manager = requireNotNull(context.getSystemService<AlarmManager>())
    override fun cancel(requestCode: Int) { manager.cancel(pending(requestCode, PendingIntent.FLAG_NO_CREATE) ?: return) }
    override fun schedule(requestCode: Int, at: Instant) { manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), requireNotNull(pending(requestCode, PendingIntent.FLAG_UPDATE_CURRENT))) }
    private fun pending(code: Int, flags: Int): PendingIntent? = PendingIntent.getBroadcast(context, code, Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.ACTION_REMIND).putExtra(ReminderReceiver.EXTRA_DAY, code), flags or PendingIntent.FLAG_IMMUTABLE)
}

class AndroidReminderDataCleaner(private val store: ReminderStore, private val scheduler: ReminderScheduler) : ReminderDataCleaner {
    override suspend fun clearReminderData() { scheduler.cancelAll(); store.clear() }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? SpeakLoopApplication ?: return
        val day = intent.getIntExtra(EXTRA_DAY, -1)
        if (intent.action == ACTION_REMIND && day in 1..7) app.container.reminderScheduler.onAlarmFired(day) { ReminderNotifications.show(context) }
        else app.container.reminderScheduler.restoreOrCancel()
    }
    companion object { const val ACTION_REMIND = "com.fireprogram.speakloop.REMIND"; const val EXTRA_DAY = "weekday" }
}

object ReminderNotifications {
    private const val CHANNEL = "practice-reminder"
    fun show(context: Context) {
        val manager = requireNotNull(context.getSystemService<NotificationManager>())
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "练习提醒", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(7001, android.app.Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.ic_popup_reminder).setContentTitle("SpeakLoop").setContentText("打开应用开始今天的练习").setContentIntent(open).setAutoCancel(true).build())
    }
}
