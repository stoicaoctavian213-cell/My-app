package com.apple.siri.clean

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Собственные таймеры и будильники Siri. Работают, даже если системное приложение «Часы»
 * недоступно или запретило сторонним приложениям ставить таймеры (так бывает на HyperOS).
 * Используют AlarmManager.setAlarmClock: он точный и не требует специальных разрешений.
 */
object LocalAlarm {
    private const val CH = "siri_alarm"
    private fun sp(c: Context) = c.getSharedPreferences("siri_local_alarms", Context.MODE_PRIVATE)
    private fun ru() = Locale.getDefault().language == "ru"

    private fun channel(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) != null) return
        val ch = NotificationChannel(CH, if (ru()) "Siri: таймеры и будильники" else "Siri timers and alarms", NotificationManager.IMPORTANCE_HIGH)
        ch.setSound(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        )
        ch.enableVibration(true)
        ch.vibrationPattern = longArrayOf(0, 500, 300, 500, 300, 500)
        nm.createNotificationChannel(ch)
    }

    private fun pending(ctx: Context, id: Int, label: String, timer: Boolean, flags: Int): PendingIntent? {
        val i = Intent(ctx, LocalAlarmReceiver::class.java)
            .putExtra("id", id).putExtra("label", label).putExtra("timer", timer)
        return PendingIntent.getBroadcast(ctx, id, i, flags or PendingIntent.FLAG_IMMUTABLE)
    }

    @Synchronized
    private fun load(ctx: Context): JSONArray = try { JSONArray(sp(ctx).getString("list", "[]")) } catch (_: Exception) { JSONArray() }

    @Synchronized
    private fun store(ctx: Context, a: JSONArray) { sp(ctx).edit().putString("list", a.toString()).apply() }

    fun schedule(ctx: Context, at: Long, label: String, timer: Boolean): Boolean = try {
        channel(ctx)
        var id = ((at / 1000) % 1_000_000_000L).toInt()
        val a = load(ctx)
        val used = (0 until a.length()).map { a.getJSONObject(it).getInt("id") }.toSet()
        while (id in used) id++
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val show = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pending(ctx, id, label, timer, PendingIntent.FLAG_UPDATE_CURRENT)!!)
        a.put(JSONObject().put("id", id).put("at", at).put("label", label).put("timer", timer))
        store(ctx, a)
        true
    } catch (e: Exception) { false }

    /** После перезагрузки AlarmManager пустой: восстанавливаем будущие. */
    fun reschedule(ctx: Context) {
        try {
            val now = System.currentTimeMillis()
            val a = load(ctx)
            val keep = JSONArray()
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val show = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                if (o.getLong("at") <= now) continue
                am.setAlarmClock(
                    AlarmManager.AlarmClockInfo(o.getLong("at"), show),
                    pending(ctx, o.getInt("id"), o.getString("label"), o.getBoolean("timer"), PendingIntent.FLAG_UPDATE_CURRENT)!!
                )
                keep.put(o)
            }
            store(ctx, keep)
        } catch (_: Exception) {}
    }

    fun cancelAll(ctx: Context): Int {
        var n = 0
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val a = load(ctx)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                pending(ctx, o.getInt("id"), "", true, PendingIntent.FLAG_UPDATE_CURRENT)?.let { am.cancel(it); n++ }
            }
            store(ctx, JSONArray())
        } catch (_: Exception) {}
        return n
    }

    fun fire(ctx: Context, id: Int, label: String, timer: Boolean) {
        try {
            channel(ctx)
            val open = PendingIntent.getActivity(ctx, 1, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val title = if (timer) (if (ru()) "Таймер" else "Timer") else (if (ru()) "Будильник" else "Alarm")
            val text = if (label.isBlank() || label == "Siri") (if (timer) (if (ru()) "Время вышло" else "Time's up") else (if (ru()) "Пора вставать" else "Wake up")) else label
            val b = NotificationCompat.Builder(ctx, CH)
                .setSmallIcon(R.drawable.ic_fg)
                .setContentTitle(title).setContentText(text)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setAutoCancel(true)
                .setContentIntent(open)
                .setTimeoutAfter(60_000)
            if (Build.VERSION.SDK_INT < 26) {
                b.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), android.media.AudioManager.STREAM_ALARM)
                b.setVibrate(longArrayOf(0, 500, 300, 500, 300, 500))
            }
            val n = b.build()
            n.flags = n.flags or Notification.FLAG_INSISTENT   // звук повторяется, пока не смахнёшь
            ctx.getSystemService(NotificationManager::class.java).notify(id, n)
            // убираем сработавший из списка
            val a = load(ctx)
            val keep = JSONArray()
            for (i in 0 until a.length()) if (a.getJSONObject(i).getInt("id") != id) keep.put(a.getJSONObject(i))
            store(ctx, keep)
        } catch (_: Exception) {}
    }
}

class LocalAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        LocalAlarm.fire(ctx, i.getIntExtra("id", 0), i.getStringExtra("label").orEmpty(), i.getBooleanExtra("timer", true))
    }
}
