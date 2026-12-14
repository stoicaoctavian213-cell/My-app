package com.apple.siri.clean

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject

data class Note(
    val key: String, val pkg: String, val app: String, val who: String,
    val text: String, val time: Long, val msg: Boolean, var read: Boolean = false
)

object NotifStore {
    private val items = ArrayList<Note>()
    private var loaded = false
    private const val MAX = 80
    @Volatile var service: SiriNotificationListener? = null

    private fun sp(c: Context) = c.getSharedPreferences("siri_notes", Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)

    @Synchronized
    private fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        try {
            val a = JSONArray(sp(ctx).getString("notes", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                items.add(Note(o.getString("k"), o.getString("p"), o.getString("a"), o.getString("w"), o.getString("t"), o.getLong("m"), o.getBoolean("g"), o.optBoolean("r")))
            }
        } catch (_: Exception) {}
    }

    private fun persist(ctx: Context) {
        val a = JSONArray()
        items.forEach { n ->
            a.put(JSONObject().put("k", n.key).put("p", n.pkg).put("a", n.app).put("w", n.who).put("t", n.text).put("m", n.time).put("g", n.msg).put("r", n.read))
        }
        sp(ctx).edit().putString("notes", a.toString()).apply()
    }

    @Synchronized
    fun add(ctx: Context, n: Note) {
        load(ctx)
        // Повтор одного и того же уведомления (обновление/перепост) отсекаем, а два одинаковых «ок» с разницей во времени сохраняем
        if (items.any { it.key == n.key || (it.pkg == n.pkg && it.who == n.who && it.text == n.text && kotlin.math.abs(it.time - n.time) < 30_000L) }) return
        items.add(n)
        val cut = System.currentTimeMillis() - 48L * 3600_000
        items.removeAll { it.time < cut }
        while (items.size > MAX) items.removeAt(0)
        persist(ctx)
    }

    @Synchronized
    fun recent(ctx: Context, onlyMsg: Boolean): List<Note> {
        load(ctx)
        val cut = System.currentTimeMillis() - 24L * 3600_000
        return items.filter { it.time >= cut && (!onlyMsg || it.msg) }.sortedBy { it.time }
    }

    @Synchronized
    fun markRead(ctx: Context, list: List<Note>) {
        list.forEach { it.read = true }
        persist(ctx)
    }

    private fun isMessaging(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        return NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n) != null ||
            n.category == Notification.CATEGORY_MESSAGE
    }

    private fun namesOf(sbn: StatusBarNotification): List<String> {
        val n = sbn.notification
        val out = ArrayList<String>()
        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)?.let { ms ->
            ms.conversationTitle?.toString()?.let { out.add(it) }
            ms.messages.forEach { m -> m.person?.name?.toString()?.let { out.add(it) } }
        }
        n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.let { out.add(it) }
        return out.distinct()
    }

    /** Отвечает на последнее сообщение от [who] (или на самое свежее) через кнопку «Ответить» в уведомлении. */
    fun reply(ctx: Context, who: String?, text: String): String? {
        val s = service ?: return null
        val active = try { s.activeNotifications } catch (e: Exception) { null } ?: return null
        for (sbn in active.sortedByDescending { it.postTime }) {
            if (sbn.packageName == ctx.packageName) continue
            if (!isMessaging(sbn)) continue
            val names = namesOf(sbn)
            if (who != null && names.none { Fuzzy.matches(who, it) }) continue
            val action = sbn.notification.actions?.firstOrNull { a ->
                a.actionIntent != null && a.remoteInputs?.any { it.allowFreeFormInput } == true
            } ?: continue
            val inputs = action.remoteInputs ?: continue
            val ri = inputs.firstOrNull { it.allowFreeFormInput } ?: continue
            val data = Intent()
            val b = Bundle()
            b.putCharSequence(ri.resultKey, text)
            RemoteInput.addResultsToIntent(inputs, data, b)
            try {
                action.actionIntent.send(ctx, 0, data)
                return names.firstOrNull() ?: sbn.packageName
            } catch (e: PendingIntent.CanceledException) { continue }
        }
        return null
    }
}

class SiriNotificationListener : NotificationListenerService() {
    private val msgHints = listOf(
        "whatsapp", "telegram", "viber", "threema", "signal", "vkontakte", "orca", "messaging", "mms", "sms",
        "android.gm", "discord", "slack", "skype", "line.android", "wechat", "tencent.mm", "icq", "instagram"
    )

    override fun onListenerConnected() {
        NotifStore.service = this
        try { activeNotifications?.forEach { handle(it) } } catch (_: Exception) {}
    }

    override fun onListenerDisconnected() {
        if (NotifStore.service === this) NotifStore.service = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) handle(sbn)
    }

    private fun label(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) { pkg }

    private fun handle(sbn: StatusBarNotification) {
        try {
            if (sbn.packageName == packageName) return
            val n = sbn.notification ?: return
            if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
            if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return
            when (n.category) {
                Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_CALL, Notification.CATEGORY_PROGRESS,
                Notification.CATEGORY_SERVICE, Notification.CATEGORY_SYSTEM, Notification.CATEGORY_STATUS -> return
            }
            val app = label(sbn.packageName)
            val ms = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
            if (ms != null && ms.messages.isNotEmpty()) {
                val convo = ms.conversationTitle?.toString()
                val meKey = ms.user.key
                for (m in ms.messages) {
                    val pk = m.person?.key
                    if (pk != null && meKey != null && pk == meKey) continue
                    val txt = m.text?.toString()?.trim().orEmpty()
                    if (txt.isEmpty()) continue
                    val sender = m.person?.name?.toString()
                    val who = when {
                        sender != null && convo != null && sender != convo -> "$sender ($convo)"
                        sender != null -> sender
                        convo != null -> convo
                        else -> n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: app
                    }
                    val t = if (m.timestamp > 0) m.timestamp else sbn.postTime
                    NotifStore.add(applicationContext, Note(sbn.key + "|" + t, sbn.packageName, app, who, txt, t, true))
                }
                return
            }
            val ex = n.extras
            val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("; ") { it.toString() }.orEmpty()
            val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
            val body = text.ifEmpty { lines }
            if (title.isEmpty() && body.isEmpty()) return
            val isMsg = n.category == Notification.CATEGORY_MESSAGE || n.category == Notification.CATEGORY_EMAIL ||
                msgHints.any { sbn.packageName.contains(it) }
            val who = if (body.isEmpty()) app else title.ifEmpty { app }
            val what = body.ifEmpty { title }
            NotifStore.add(applicationContext, Note(sbn.key + "|" + sbn.postTime, sbn.packageName, app, who, what, sbn.postTime, isMsg))
        } catch (_: Exception) {}
    }
}
