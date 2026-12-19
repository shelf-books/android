package dev.tn3w.shelf

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.PendingIntent.FLAG_IMMUTABLE
import android.app.PendingIntent.FLAG_UPDATE_CURRENT
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import dev.tn3w.shelf.data.Habit
import dev.tn3w.shelf.data.Settings
import dev.tn3w.shelf.data.Shelf
import dev.tn3w.shelf.widget.EXTRA_WORK
import dev.tn3w.shelf.widget.OPEN_BOOK
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

private const val CHANNEL = "reminder"
private const val NOTIFICATION = 3
const val DAY_MINUTES = 24 * 60

val Settings.reminds
    get() = reminder && dailyGoal > 0

fun reminderTime(minutes: Int): LocalTime =
    LocalTime.ofSecondOfDay(minutes.coerceIn(0, DAY_MINUTES - 1) * 60L)

internal fun nextReminder(now: LocalDateTime, minutes: Int): LocalDateTime {
    val today = now.toLocalDate().atTime(reminderTime(minutes))
    return if (today > now) today else today.plusDays(1)
}

fun scheduleReminder(context: Context, settings: Settings) {
    val alarms = context.getSystemService(AlarmManager::class.java)
    val intent = Intent(context, ReminderReceiver::class.java)
    val pending = PendingIntent.getBroadcast(
        context, 0, intent, FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT,
    )
    if (!settings.reminds) return alarms.cancel(pending)

    val next = nextReminder(LocalDateTime.now(), settings.reminderTime)
    val millis = next.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pending)
}

fun dismissReminder(context: Context) =
    context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)

private fun Context.reminderMessage(habit: Habit): String {
    val left = habit.goal - habit.today
    val (message, pages) = when {
        habit.today > 0 -> R.plurals.pages_left to left
        habit.streak > 0 -> R.plurals.keep_streak to habit.goal
        else -> R.plurals.start_streak to habit.goal
    }
    return resources.getQuantityString(message, pages, pages)
}

private fun Context.reminderTitle(habit: Habit) = if (habit.streak > 0) {
    resources.getQuantityString(R.plurals.day_streak, habit.streak, habit.streak)
} else {
    getString(R.string.daily_goal)
}

private fun Context.openReading(work: Int?): PendingIntent {
    val intent = Intent(this, MainActivity::class.java)
    if (work != null) {
        intent.setAction(OPEN_BOOK)
            .setData("shelf://book/$work".toUri())
            .putExtra(EXTRA_WORK, work)
    }
    return PendingIntent.getActivity(
        this, 0, intent, FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT,
    )
}

private fun Context.showReminder(habit: Habit, work: Int?) {
    val channel = NotificationChannelCompat
        .Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT)
        .setName(getString(R.string.reminder))
        .build()
    NotificationManagerCompat.from(this).createNotificationChannel(channel)
    val notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.widget_flame)
        .setContentTitle(reminderTitle(habit))
        .setContentText(reminderMessage(habit))
        .setContentIntent(openReading(work))
        .setCategory(Notification.CATEGORY_REMINDER)
        .setAutoCancel(true)
        .build()
    getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification)
}

suspend fun ShelfApp.remind() {
    val settings = library.settings.first()
    scheduleReminder(this, settings)
    val habit = library.habit.first()
    if (!settings.reminds || habit.done) return

    val reading = library.saved.first().firstOrNull { it.shelf == Shelf.Reading }
    showReminder(habit, reading?.work)
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as ShelfApp
        val result = goAsync()
        app.scope.launch {
            try {
                app.remind()
            } finally {
                result.finish()
            }
        }
    }
}
