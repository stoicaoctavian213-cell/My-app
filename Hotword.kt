package com.apple.siri.clean

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread
import android.os.PowerManager

/** «Привет, Сири» / «Hey Siri»: фоновое прослушивание ключевой фразы. */
object Hotword {
    @Volatile var paused = false
    const val LAUNCH_NOTIF = 4712

    // «сири» в разных написаниях, которые отдаёт распознавание речи; «Сирия/Сирии» не считаем
    private val wake = Regex("(?<![\\p{L}])(сири|сэри|сери|сирри|siri|siry|seri|sirí)(?![\\p{L}])")

    /** null — ключевой фразы нет; иначе команда, сказанная после неё (может быть пустой). */
    fun match(text: String): String? {
        val l = text.lowercase().replace('ё', 'е')
        val m = wake.find(l) ?: return null
        return l.substring(m.range.last + 1).trim(' ', ',', '.', '!', '?', ':', '-')
    }

    fun enabled(ctx: Context) = Prefs.hotword(ctx)

    fun hasMic(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun start(ctx: Context): Boolean {
        if (!hasMic(ctx)) return false
        return try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, HotwordService::class.java)); true
        } catch (e: Exception) { false }
    }

    fun stop(ctx: Context) {
        try { ctx.stopService(Intent(ctx, HotwordService::class.java)) } catch (_: Exception) {}
        setBeepMuted(ctx, false)
    }

    /** Оверлей занял микрофон: слушалку приостанавливаем. */
    fun pause(ctx: Context) {
        paused = true
        HotwordService.instance?.pauseListening()
        setBeepMuted(ctx, false)
    }

    fun resume() {
        paused = false
        HotwordService.instance?.resumeListening()
    }

    fun newRecognizer(ctx: Context): SpeechRecognizer {
        val g = ComponentName("com.google.android.googlequicksearchbox", "com.google.android.voicesearch.serviceapi.GoogleRecognitionService")
        return try {
            ctx.packageManager.getServiceInfo(g, 0)
            SpeechRecognizer.createSpeechRecognizer(ctx, g)
        } catch (e: Exception) {
            SpeechRecognizer.createSpeechRecognizer(ctx)
        }
    }

    /** Глушим музыкальный поток на время прослушивания, чтобы не пищало при каждом перезапуске. Флаг хранится, чтобы не остаться без звука. */
    fun setBeepMuted(ctx: Context, mute: Boolean) {
        try {
            val a = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val sp = ctx.getSharedPreferences("siri", Context.MODE_PRIVATE)
            if (mute) {
                if (a.isMusicActive || sp.getBoolean("beep_muted", false)) return
                a.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                sp.edit().putBoolean("beep_muted", true).apply()
            } else if (sp.getBoolean("beep_muted", false)) {
                a.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                sp.edit().putBoolean("beep_muted", false).apply()
            }
        } catch (_: Exception) {}
    }
}

/**
 * Постоянная прослушка «Привет, Сири» без перезапусков: микрофон открыт всё время (AudioRecord),
 * звук сразу идёт в офлайн-распознаватель Vosk. Ничего не пищит, музыку не перебивает и не уходит в интернет.
 * Модель русского языка (~45 МБ) скачивается один раз при первом включении.
 */
class HotwordService : Service() {
    companion object {
        @Volatile var instance: HotwordService? = null
        private const val CH = "siri_hotword"
        private const val ID = 4711
        private const val MODEL = "vosk-model-small-ru-0.22"
        private const val URL_MODEL = "https://alphacephei.com/vosk/models/$MODEL.zip"

        /** Модель живёт дольше службы: перезапуск службы больше не загружает ~45 МБ заново и не теряет память. */
        @Volatile private var sharedModel: Model? = null
    }

    private val h = Handler(Looper.getMainLooper())
    private var model: Model?
        get() = sharedModel
        set(v) { sharedModel = v }
    @Volatile private var running = false
    private var loading = false
    private var listener: Listener? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        Hotword.setBeepMuted(this, false)         // на случай, если прошлая версия оставила звук выключенным
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Hotword.hasMic(this)) { stopSelf(); return START_NOT_STICKY }
        try {
            val n = notification(statusText())
            if (Build.VERSION.SDK_INT >= 30) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(ID, n)
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        running = true
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "siri:hotword")
                .apply { setReferenceCounted(false); acquire() }
        }
        if (model == null) loadModel() else startListener()
        return START_STICKY
    }

    private fun statusText(): String = if (model != null) "Скажи «Привет, Сири»" else "Готовлю распознавание…"

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null)
            nm.createNotificationChannel(NotificationChannel(CH, "Siri", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle("Siri")
            .setContentText(text)
            .setOngoing(true).setSilent(true).setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    private fun show(text: String) {
        h.post { if (running) getSystemService(NotificationManager::class.java).notify(ID, notification(text)) }
    }

    // ---------------------------------------------------------------- модель

    private fun loadModel() {
        if (loading) return
        loading = true
        thread(name = "siri-model") {
            try {
                val dir = File(filesDir, MODEL)
                if (!dir.isDirectory) download(dir)
                model = try {
                    Model(dir.absolutePath)
                } catch (e: Throwable) {
                    // повреждённую модель удаляем, чтобы при следующей попытке скачать заново (раньше это зацикливалось навсегда)
                    dir.deleteRecursively()
                    throw e
                }
                h.post { loading = false; if (running) { show(statusText()); startListener() } }
            } catch (e: Throwable) {
                show("Не удалось скачать модель. Проверь интернет, повторю через минуту")
                h.post { loading = false; h.postDelayed({ if (running && model == null) loadModel() }, 60_000) }
            }
        }
    }

    private fun download(dir: File) {
        val tmp = File(filesDir, "model_tmp")
        tmp.deleteRecursively()
        tmp.mkdirs()
        val zip = File(tmp, "m.zip")
        val c = URL(URL_MODEL).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 30_000
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val total = c.contentLength
            var done = 0L
            var shown = -10
            c.inputStream.use { input ->
                zip.outputStream().use { out ->
                    val b = ByteArray(65536)
                    while (true) {
                        if (!running) throw IOException("stopped")
                        val n = input.read(b)
                        if (n < 0) break
                        out.write(b, 0, n)
                        done += n
                        val p = if (total > 0) (done * 100 / total).toInt() else 0
                        if (p >= shown + 10) { shown = p; show("Скачиваю модель речи: $p%") }
                    }
                }
            }
        } finally { c.disconnect() }
        val root = tmp.canonicalPath + File.separator
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val f = File(tmp, e.name)
                if (!f.canonicalPath.startsWith(root)) throw IOException("bad zip")
                if (e.isDirectory) f.mkdirs() else {
                    f.parentFile?.mkdirs()
                    f.outputStream().use { z.copyTo(it) }
                }
            }
        }
        // переименование в самом конце: недокачанная модель не считается готовой
        if (!File(tmp, MODEL).renameTo(dir)) throw IOException("rename")
        tmp.deleteRecursively()
    }

    // ---------------------------------------------------------------- прослушка

    private fun startListener() {
        val m = model ?: return
        if (!running || Hotword.paused || listener != null) return
        listener = Listener(m).also { it.start() }
    }

    private fun stopListener() {
        val l = listener ?: return
        listener = null
        l.stopped = true
        try { l.join(700) } catch (_: Exception) {}   // дожидаемся, пока микрофон освободится
    }

    fun pauseListening() {
        h.removeCallbacksAndMessages(null)
        stopListener()
    }

    fun resumeListening() {
        if (!running) return
        h.removeCallbacksAndMessages(null)
        h.postDelayed({ if (model == null) loadModel() else startListener() }, 800)
    }

    private inner class Listener(private val m: Model) : Thread("siri-listen") {
        @Volatile var stopped = false

        private fun inCall(): Boolean =
            (getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode != AudioManager.MODE_NORMAL

        override fun run() {
            while (!stopped) {
                if (inCall()) { pauseFor(2000); continue }
                try { listen() } catch (_: Throwable) {}
                pauseFor(1000)                    // сюда попадаем только если микрофон отвалился или начался звонок
            }
        }

        private fun pauseFor(ms: Long) {
            val end = SystemClock.elapsedRealtime() + ms
            while (!stopped && SystemClock.elapsedRealtime() < end) sleep(50)
        }

        private fun listen() {
            val rate = 16000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) return
            var ar: AudioRecord? = null
            var rec: Recognizer? = null
            try {
                val a = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 32000))
                ar = a
                if (a.state != AudioRecord.STATE_INITIALIZED) return
                val r = Recognizer(m, rate.toFloat())
                rec = r
                a.startRecording()
                val buf = ShortArray(3200)        // 0,2 с
                var heardAt = 0L                  // когда ключевая фраза впервые мелькнула в черновике
                var draft = ""
                var checkAt = 0L
                while (!stopped) {
                    val n = a.read(buf, 0, buf.size)
                    if (n < 0) return
                    if (n == 0) continue
                    val now = SystemClock.elapsedRealtime()
                    if (now >= checkAt) { checkAt = now + 1500; if (inCall()) return }
                    // ждём конца фразы, чтобы получить и команду после «Сири»
                    if (r.acceptWaveForm(buf, n)) {
                        val text = JSONObject(r.result).optString("text")
                        val cmd = Hotword.match(text) ?: if (heardAt != 0L) Hotword.match(draft) else null
                        heardAt = 0L
                        if (cmd != null) { wake(cmd); return }
                    } else {
                        val part = JSONObject(r.partialResult).optString("partial")
                        if (Hotword.match(part) != null) {
                            draft = part
                            if (heardAt == 0L) heardAt = now
                        }
                        if (heardAt != 0L && now - heardAt > 4000) { wake(Hotword.match(draft).orEmpty()); return }
                    }
                }
            } finally {
                try { ar?.stop() } catch (_: Exception) {}
                try { ar?.release() } catch (_: Exception) {}
                rec?.close()
            }
        }

        private fun wake(cmd: String) {
            if (stopped) return
            stopped = true
            h.post {
                if (!running || Hotword.paused) return@post
                listener = null
                Hotword.paused = true
                ScreenContext.bitmap = null; ScreenContext.text = ""; ScreenContext.app = ""
                ScreenContext.focusedText = ""; ScreenContext.selectedAny = ""
                // даём потоку закрыть микрофон, потом открываем окно
                h.postDelayed({ launchOverlay(cmd) }, 120)
            }
        }
    }

    private fun launchOverlay(cmd: String) {
        val i = Intent(this, SiriOverlayActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (cmd.isNotBlank()) i.putExtra("cmd", cmd)
        var started = try { startActivity(i); true } catch (e: Exception) { false }
        // Android 10+ не даёт запускать окна из фона без «Поверх других приложений».
        // Запасной путь: уведомление с полноэкранным интентом.
        if (Build.VERSION.SDK_INT >= 29 && (!started || !Settings.canDrawOverlays(this))) {
            try {
                val nm = getSystemService(NotificationManager::class.java)
                if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel("siri_wake") == null)
                    nm.createNotificationChannel(NotificationChannel("siri_wake", "Siri wake", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
                val pi = PendingIntent.getActivity(this, 2, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                nm.notify(
                    Hotword.LAUNCH_NOTIF,
                    NotificationCompat.Builder(this, "siri_wake").setSmallIcon(R.drawable.ic_fg).setContentTitle("Siri")
                        .setPriority(NotificationCompat.PRIORITY_MAX).setCategory(NotificationCompat.CATEGORY_CALL)
                        .setFullScreenIntent(pi, true).setContentIntent(pi).setAutoCancel(true).setTimeoutAfter(15_000).build()
                )
            } catch (_: Exception) {}
        }
        // если окно так и не открылось, через 20 с продолжаем слушать
        h.postDelayed({ if (Hotword.paused && SiriOverlayActivity.alive.not()) Hotword.resume() }, 20_000)
    }

    override fun onDestroy() {
        running = false
        h.removeCallbacksAndMessages(null)
        stopListener()
        try { wakeLock?.release() } catch (_: Exception) {}
        if (instance === this) instance = null
        super.onDestroy()                        // модель не закрываем: поток мог ещё не выйти, память вернёт система
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        try { LocalAlarm.reschedule(ctx) } catch (_: Throwable) {}
        try { Hotword.setBeepMuted(ctx, false) } catch (_: Throwable) {}
        try { if (Prefs.hotword(ctx)) Hotword.start(ctx) } catch (_: Throwable) {}
    }
}
