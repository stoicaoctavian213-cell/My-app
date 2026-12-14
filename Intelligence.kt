package com.apple.siri.clean

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Функции Apple Intelligence, которыми управляют только голосом (без кнопок):
 * Writing Tools (переписать / исправить / сократить / резюме… с заменой текста прямо в поле ввода),
 * Compose, Smart Reply, приоритетные уведомления, память («запомни…»), контекст разговора, Image Playground.
 */
object Intelligence {
    private fun tr(ru: Boolean, r: String, e: String) = if (ru) r else e

    // ------------------------------------------------------------------ вспомогательное

    /** null — нет ключа ИИ; "" — сбой связи или ключа; иначе ответ модели. */
    private suspend fun ai(ctx: Context, prompt: String, system: String): String? {
        val r = AiClient.ask(ctx, prompt, system) ?: return null
        return if (AiClient.isFailure(r)) "" else r
    }

    private fun failReply(ru: Boolean) = Reply(
        tr(ru, "Не получилось связаться с ИИ. Проверь интернет и ключ в приложении Siri (при VPN попробуй включить или выключить его).",
            "I couldn't reach the AI service. Check your internet connection and the key in the Siri app.")
    )

    private fun clip(ctx: Context) = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private fun readClipboard(ctx: Context): String? = try {
        clip(ctx).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim()?.ifEmpty { null }
    } catch (e: Exception) { null }

    private fun copy(ctx: Context, text: String) {
        try { clip(ctx).setPrimaryClip(ClipData.newPlainText("Siri", text)) } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ память («запомни…»)

    private fun sp(c: Context) = c.getSharedPreferences("siri_memory", Context.MODE_PRIVATE)

    fun notes(c: Context): List<String> =
        (sp(c).getString("notes", "") ?: "").split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    private fun saveNotes(c: Context, list: List<String>) {
        sp(c).edit().putString("notes", list.joinToString("\n")).apply()
    }

    /** Как пользователь просил себя называть («называй меня Арбуз»). Любое имя или прозвище. */
    fun nick(c: Context): String? = sp(c).getString("nick", null)?.trim()?.ifEmpty { null }

    /** ", Арбуз" для вставки в обращение («Привет, Арбуз!») или пусто, если имя не задано. */
    fun addr(c: Context): String = nick(c)?.let { ", $it" } ?: ""

    private fun setNick(c: Context, v: String?) {
        val e = sp(c).edit()
        if (v == null) e.remove("nick") else e.putString("nick", v)
        e.apply()
    }

    private fun cleanName(raw: String): String {
        val n = raw.trim().trim('.', '!', '?', ',', '«', '»', '"').replace(Regex("(?i)\\s*(пожалуйста|please)$"), "").trim().take(40)
        return n.replaceFirstChar { it.uppercase() }
    }

    private fun stems(s: String): List<String> =
        Fuzzy.norm(s).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 4 }.map { it.take(5) }

    fun memoryCommand(ctx: Context, q: String, l: String, ru: Boolean): Reply? {
        // --- как меня называть
        if (Regex("^(?:перестань называть меня.*|называй меня по[- ]старому|называй меня как раньше|забудь,? как меня зовут|забудь мо[её] имя|забудь мо[её] прозвище|stop calling me.*)[.!]*$").matches(l)) {
            val had = nick(ctx) != null
            setNick(ctx, null)
            return Reply(if (had) tr(ru, "Хорошо, больше не буду так называть.", "Okay, I won't call you that anymore.") else tr(ru, "Я и так не использую прозвище.", "I'm not using a nickname anyway."))
        }
        val nm = Regex("(?i)^(?:называй|зови|величай)\\s+меня\\s+(?:как\\s+)?(.+)$").find(q)
            ?: Regex("(?i)^обращайся\\s+ко\\s+мне\\s+(?:как\\s+|по\\s+имени\\s+)?(.+)$").find(q)
            ?: Regex("(?i)^call\\s+me\\s+(.+)$").find(q)
        if (nm != null) {
            val name = cleanName(nm.groupValues[1])
            if (name.isBlank()) return Reply(tr(ru, "Как тебя называть?", "What should I call you?"))
            setNick(ctx, name)
            return Reply(tr(ru, "Хорошо, буду называть тебя $name.", "Okay, I'll call you $name."))
        }
        if (l.contains("как меня зовут") || l.contains("как ты меня называешь") || l.contains("what's my name") || l.contains("what is my name") || l.contains("what do you call me")) {
            val n = nick(ctx)
            return Reply(if (n != null) tr(ru, "Тебя зовут $n.", "Your name is $n.") else tr(ru, "Пока не знаю. Скажи: «называй меня …».", "I don't know yet. Say: 'call me …'."))
        }
        Regex("(?i)^(?:запомни|запомните|remember)[,:]?\\s+(?:что\\s+|that\\s+)?(.+)$").find(q)?.let { m ->
            val note = m.groupValues[1].trim().trimEnd('.', '!')
            if (note.isBlank()) return Reply(tr(ru, "Что запомнить?", "What should I remember?"))
            saveNotes(ctx, (notes(ctx) + note).distinct().takeLast(60))
            return Reply(tr(ru, "Запомнила: $note.", "Got it. I'll remember: $note."))
        }
        Regex("(?i)^(?:меня зовут|моё имя|мое имя|my name is)\\s+(.+)$").find(q)?.let { m ->
            val name = cleanName(m.groupValues[1])
            if (name.isNotBlank()) {
                setNick(ctx, name)
                return Reply(tr(ru, "Приятно познакомиться, $name!", "Nice to meet you, $name!"))
            }
        }
        if (l.contains("что ты помнишь") || l.contains("что ты запомнила") || l.contains("что я просил запомнить") ||
            l.contains("что я просила запомнить") || l.contains("what do you remember") || l.contains("what did i ask you to remember")) {
            val n = notes(ctx)
            return Reply(if (n.isEmpty()) tr(ru, "Пока я ничего не запомнила. Скажи: «запомни, что…».", "I haven't remembered anything yet. Say 'remember that…'.")
            else n.joinToString("\n") { "• $it" })
        }
        Regex("(?i)^(?:забудь|удали из памяти|forget)[,:]?\\s+(.+)$").find(q)?.let { m ->
            val what = m.groupValues[1].trim().trimEnd('.', '!')
            if (Regex("(?i)^(?:всё|все|всю память|всё что запомнила|everything|all|it all)$").matches(what)) {
                val n = notes(ctx).size
                saveNotes(ctx, emptyList())
                return Reply(if (n == 0) tr(ru, "Памяти и так пусто.", "My memory is already empty.") else tr(ru, "Всё забыла.", "I've forgotten everything."))
            }
            val st = stems(what)
            if (st.isEmpty()) return Reply(tr(ru, "Что именно забыть?", "What exactly should I forget?"))
            val keep = ArrayList<String>()
            var removed = 0
            for (note in notes(ctx)) {
                val nn = Fuzzy.norm(note)
                if (st.all { nn.contains(it) }) removed++ else keep.add(note)
            }
            if (removed == 0) return Reply(tr(ru, "Не нашла такой записи.", "I couldn't find that in my notes."))
            saveNotes(ctx, keep)
            return Reply(tr(ru, "Забыла.", "Forgotten."))
        }
        return null
    }

    // ------------------------------------------------------------------ контекст разговора

    private class Turn(val q: String, val a: String, val t: Long)
    private val turns = ArrayList<Turn>()

    private fun history(): String = synchronized(turns) {
        val cut = System.currentTimeMillis() - 5 * 60_000L
        turns.removeAll { it.t < cut }
        turns.joinToString("\n") { "User: ${it.q}\nSiri: ${it.a}" }
    }

    private fun addTurn(q: String, a: String) = synchronized(turns) {
        turns.add(Turn(q.take(300), a.take(400), System.currentTimeMillis()))
        while (turns.size > 6) turns.removeAt(0)
    }

    private const val LONG_SYSTEM =
        "You are Siri on Apple Intelligence. Answer helpfully and clearly in the user's language in up to about 6 short sentences. Plain text only, no markdown."

    /** Обычный вопрос: с памятью («запомни…») и контекстом последних реплик («а завтра?»). */
    suspend fun chat(ctx: Context, q: String): String? {
        val wantLong = Regex("подробн|объясни|расскажи|explain|in detail|tell me about|как работает|how does").containsMatchIn(q.lowercase())
        val sys = StringBuilder(if (wantLong) LONG_SYSTEM else Assistant.SYSTEM)
        val n = notes(ctx)
        if (n.isNotEmpty()) sys.append("\nPersonal notes the user asked you to remember (use them only when relevant):\n").append(n.joinToString("\n") { "- $it" })
        sys.append("\nCurrent date and time: ").append(SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", Locale.ENGLISH).format(Date())).append('.')
        nick(ctx)?.let { sys.append("\nThe user asked to be called \"").append(it).append("\". Address them by this exact name now and then, naturally, not in every sentence. Never translate or change the name.") }
        val h = history()
        val prompt = if (h.isEmpty()) q else "Recent conversation:\n$h\n\nUser now says: $q"
        val r = AiClient.ask(ctx, prompt, sys.toString())
        if (r != null && r.isNotBlank() && !AiClient.isFailure(r)) addTurn(q, r)
        return r
    }

    // ------------------------------------------------------------------ Writing Tools

    private val writeVerbs = Regex(
        "(измени|поменяй|перепиши|переформулируй|перефразируй|исправь|поправь|улучши|сократи|укороти|удлини|расширь|сделай|преврати|" +
            "переделай|отредактируй|отшлифуй|причеши|суммируй|резюмируй|подведи итог|выдели|переведи|" +
            "rewrite|rephrase|reword|proofread|summari[sz]e|improve|shorten|expand|edit|fix|polish|translate|make|turn)"
    )
    private val textNouns = Regex(
        "(текст|сообщени|письм|написан|фраз|предложени|абзац|пост|заметк|комментари|ответ|черновик|" +
            "text|message|email|draft|sentence|paragraph|post|note|comment|reply)"
    )
    private val styleWords = Regex(
        "(вежлив|дружелюб|профессиональ|делов|формальн|неформальн|кратк|коротк|короч|подробн|длинн|проще|понятн|смешн|шутлив|игрив|" +
            "уверенн|мягч|жестч|грамот|ошибк|орфограф|пунктуац|списк|таблиц|ключев|пункт|итог|" +
            "polite|friendly|professional|formal|casual|concise|shorter|longer|simpler|funny|confident|grammar|mistakes|spelling|bullet|table|key points|summary)"
    )
    private val proofRe = Regex("(проверь|вычитай|check)\\S*\\s+.*(ошибк|грамот|орфограф|grammar|spelling|mistake|текст|text)")
    private val notWriting = Regex("фото|селфи|видео|фонар|громк|тише|звонок|будильник|таймер|музык|трек|камер|яркост|wifi|вайфай|bluetooth|блютуз")

    fun isWriting(l: String): Boolean {
        if (notWriting.containsMatchIn(l)) return false
        if (proofRe.containsMatchIn(l)) return true
        if (Regex("суммируй|резюмируй|подведи итог|summari[sz]e").containsMatchIn(l)) return true
        if (!writeVerbs.containsMatchIn(l)) return false
        if (textNouns.containsMatchIn(l) || styleWords.containsMatchIn(l)) return true
        return l.contains(':') && !Regex("переведи|translate").containsMatchIn(l)
    }

    private enum class Kind { INLINE, SELECTION, FIELD, CLIPBOARD, SCREEN }
    private class Source(val text: String, val kind: Kind, val field: SiriAccessibilityService.Field? = null)

    @Volatile private var lastEditOriginal: String? = null

    private suspend fun resolve(ctx: Context, inline: String?, allowScreen: Boolean): Source? {
        if (!inline.isNullOrBlank()) return Source(inline.trim(), Kind.INLINE)
        val svc = SiriAccessibilityService.instance
        if (svc != null) {
            val f = withContext(Dispatchers.Default) { svc.currentField() }
            if (f != null) {
                val sel = f.selected
                if (sel.isNotBlank()) return Source(sel, Kind.SELECTION, f)
                if (f.full.isNotBlank()) return Source(f.full, Kind.FIELD, f)
            }
        }
        if (ScreenContext.selectedAny.isNotBlank()) return Source(ScreenContext.selectedAny, Kind.SELECTION)
        if (ScreenContext.focusedText.isNotBlank()) return Source(ScreenContext.focusedText, Kind.FIELD)
        readClipboard(ctx)?.let { return Source(it, Kind.CLIPBOARD) }
        if (allowScreen) {
            val live = if (svc != null) withContext(Dispatchers.Default) { svc.screenText().first } else ""
            val t = live.ifBlank { ScreenContext.text }
            if (t.isNotBlank()) return Source(t.take(6000), Kind.SCREEN)
        }
        return null
    }

    suspend fun writing(ctx: Context, q: String, l: String, ru: Boolean): Reply {
        val summary = Regex("суммируй|резюмируй|подведи итог|summari[sz]e|summary|перескажи").containsMatchIn(l)
        val keyPoints = Regex("ключев|key points|главное").containsMatchIn(l)
        val table = Regex("таблиц|table").containsMatchIn(l)
        val showOnly = summary || keyPoints || table      // такие результаты показываем, а не подставляем в поле

        val inline = if (q.contains(':')) q.substringAfter(':').trim().ifEmpty { null } else null
        val instruction = if (inline != null) q.substringBefore(':').trim() else q

        val src = resolve(ctx, inline, allowScreen = summary || keyPoints) ?: return Reply(
            tr(ru, "Не вижу текста. Выдели его или скопируй и повтори команду. Можно и так: «перепиши вежливее: твой текст».",
                "I can't see any text. Select it or copy it and say that again. Or say: 'rewrite politely: your text'.")
        )

        val task = when {
            summary -> "Summarize the text in 1-3 short sentences."
            keyPoints -> "Extract the key points as short lines, each starting with '- '."
            table -> "Present the information as a plain-text table using ' | ' between columns, one row per line."
            else -> "Apply the user's instruction to the text."
        }
        val system = "You are Apple Intelligence Writing Tools. The user gives a spoken instruction and a text. $task " +
            "Keep the original language of the text unless the instruction asks to translate. Preserve the meaning, names, numbers and links. " +
            "Return ONLY the resulting text: no quotes, no preface, no explanation, no markdown."
        val res = ai(ctx, "Instruction: $instruction\n\nText:\n${src.text}", system) ?: return Reply(Assistant.NO_KEY)
        if (res.isBlank()) return failReply(ru)

        copy(ctx, res)

        val f = src.field
        val svc = SiriAccessibilityService.instance
        if (!showOnly && f != null && f.editable && svc != null) {
            val ok = withContext(Dispatchers.Default) { svc.replace(f, res) }
            if (ok) {
                lastEditOriginal = f.full
                return Reply(
                    tr(ru, "Готово, заменила ${if (src.kind == Kind.SELECTION) "выделенный текст" else "текст"}:\n\n$res\n\nЧтобы вернуть как было, скажи «верни текст».",
                        "Done, I replaced ${if (src.kind == Kind.SELECTION) "the selected text" else "the text"}:\n\n$res\n\nSay 'undo the text' to go back."),
                    speech = tr(ru, "Готово, текст заменён.", "Done, the text is replaced.")
                )
            }
        }
        return Reply(
            "$res\n\n" + tr(ru, "(скопировано в буфер обмена)", "(copied to the clipboard)"),
            speech = tr(ru, "Готово. Результат на экране и в буфере обмена.", "Done. The result is on screen and in the clipboard.")
        )
    }

    suspend fun undo(ctx: Context, l: String, ru: Boolean): Reply? {
        if (!Regex("(верни|отмени|откати|undo|revert)").containsMatchIn(l)) return null
        if (!Regex("(текст|замен|изменени|как было|прежн|text|change|edit)").containsMatchIn(l)) return null
        val orig = lastEditOriginal ?: return Reply(tr(ru, "Нечего возвращать.", "There's nothing to undo."))
        val svc = SiriAccessibilityService.instance ?: return Reply(tr(ru, "Не получилось: служба спецвозможностей Siri выключена.", "That didn't work: the Siri accessibility service is off."))
        val ok = withContext(Dispatchers.Default) {
            val f = svc.currentField()
            f != null && f.editable && svc.setText(f.node, orig)
        }
        if (ok) {
            lastEditOriginal = null
            return Reply(tr(ru, "Вернула прежний текст.", "Restored the previous text."))
        }
        copy(ctx, orig)
        return Reply(tr(ru, "Не нашла поле, куда вернуть. Прежний текст в буфере обмена.", "I couldn't find the field. The previous text is in the clipboard."))
    }

    // ------------------------------------------------------------------ Compose

    private val composeVerbs = Regex("^(напиши|написать|сочини|составь|придумай|сгенерируй|набросай|подготовь|write|compose|draft|generate)(?!\\p{L})")
    private val composeNouns = Regex(
        "(письм|эссе|пост|стать|стих|поздравлен|тост|речь|рассказ|истори|сказк|описани|объявлен|резюме|сопроводительн|отзыв|отчет|отчёт|план|сценари|идеи|идею|текст|сообщени|заметк|песн|шутк|анекдот|комплимент|" +
            "email|letter|essay|post|poem|story|speech|toast|message|review|description|plan|script|joke|song)"
    )

    fun isCompose(l: String) = composeVerbs.containsMatchIn(l) && composeNouns.containsMatchIn(l)

    suspend fun compose(ctx: Context, q: String, ru: Boolean): Reply {
        val n = notes(ctx)
        val sys = "You are Apple Intelligence Compose. Write exactly what the user asks for, ready to use, in the user's language. " +
            "Return only the text: no preface, no explanation, no markdown." +
            (if (n.isNotEmpty()) "\nFacts about the user (use only if relevant):\n" + n.joinToString("\n") { "- $it" } else "")
        val res = ai(ctx, q, sys) ?: return Reply(Assistant.NO_KEY)
        if (res.isBlank()) return failReply(ru)
        copy(ctx, res)
        return Reply(
            "$res\n\n" + tr(ru, "(скопировано в буфер обмена)", "(copied to the clipboard)"),
            speech = tr(ru, "Готово. Текст на экране и в буфере обмена.", "Done. The text is on screen and in the clipboard.")
        )
    }

    // ------------------------------------------------------------------ Smart Reply

    @Volatile private var suggestions: List<String> = emptyList()
    @Volatile private var suggestionTo: String? = null

    fun isSmartReply(l: String) = listOf(
        "предложи ответ", "подскажи ответ", "что ответить", "что мне ответить", "как ответить", "как мне ответить", "варианты ответа",
        "придумай ответ", "suggest a reply", "how should i reply", "how do i reply", "smart reply", "what should i reply"
    ).any { l.contains(it) }

    suspend fun smartReply(ctx: Context, ru: Boolean): Reply {
        if (!NotifStore.enabled(ctx)) return Reply(tr(ru, "Чтобы предлагать ответы, включи для Siri «Доступ к уведомлениям» в приложении.", "To suggest replies, turn on Notification access for Siri in the app."))
        val last = NotifStore.recent(ctx, true).lastOrNull() ?: return Reply(tr(ru, "Нет сообщения, на которое можно ответить.", "There's no message to reply to."))
        val sys = "You are Apple Intelligence Smart Reply. Suggest exactly 3 short, natural replies to the message, in the language of the message. " +
            "Make them different: agree, decline politely, ask a question. One reply per line, no numbering, no quotes, no extra text."
        val res = ai(ctx, "Message from ${last.who} (${last.app}): ${last.text}", sys) ?: return Reply(Assistant.NO_KEY)
        if (res.isBlank()) return failReply(ru)
        val list = res.lines().map { it.trim().trimStart('-', '•', '*', ' ').trim() }.filter { it.isNotEmpty() }.take(3)
        if (list.isEmpty()) return failReply(ru)
        suggestions = list
        suggestionTo = last.who
        val shown = list.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
        return Reply(
            tr(ru, "${last.who}: «${last.text}»\n\nВарианты ответа:\n$shown\n\nСкажи «отправь первый» (второй, третий), и я отвечу.",
                "${last.who}: \"${last.text}\"\n\nReply options:\n$shown\n\nSay 'send the first one' (second, third) and I'll reply."),
            speech = tr(ru, "Вот три варианта ответа. Скажи «отправь первый», чтобы ответить.", "Here are three options. Say 'send the first one' to reply.")
        )
    }

    fun sendSuggestion(ctx: Context, l: String, ru: Boolean): Reply? {
        val list = suggestions
        if (list.isEmpty()) return null
        if (!Regex("^(отправь|пошли|ответь|send|reply)").containsMatchIn(l)) return null
        val idx = when {
            Regex("перв|(^|\\s)1(\\s|$)|first|(^|\\s)one(\\s|$)").containsMatchIn(l) -> 0
            Regex("втор|(^|\\s)2(\\s|$)|second|(^|\\s)two(\\s|$)").containsMatchIn(l) -> 1
            Regex("трет|(^|\\s)3(\\s|$)|third|(^|\\s)three(\\s|$)").containsMatchIn(l) -> 2
            else -> return null
        }
        val text = list.getOrNull(idx) ?: return null
        val to = NotifStore.reply(ctx, suggestionTo, text)
            ?: return Reply(tr(ru, "Не получилось ответить: уведомление уже исчезло.", "I couldn't reply: the notification is gone."))
        suggestions = emptyList()
        return Reply(tr(ru, "Ответила ($to): «$text».", "Replied ($to): \"$text\"."))
    }

    // ------------------------------------------------------------------ Приоритетные уведомления

    fun isPriority(l: String) =
        (l.contains("важн") || l.contains("срочн") || l.contains("приоритет") || l.contains("important") || l.contains("urgent")) &&
            (l.contains("уведомл") || l.contains("сообщен") || l.contains("пришло") || l.contains("писал") || l.contains("notification") || l.contains("message"))

    suspend fun priority(ctx: Context, ru: Boolean): Reply {
        if (!NotifStore.enabled(ctx)) return Reply(tr(ru, "Включи для Siri «Доступ к уведомлениям» в приложении, и я выделю важное.", "Turn on Notification access for Siri in the app and I'll pick out what matters."))
        val all = NotifStore.recent(ctx, false).takeLast(40)
        if (all.isEmpty()) return Reply(tr(ru, "Уведомлений нет.", "No notifications."))
        val tf = SimpleDateFormat("HH:mm", Locale.getDefault())
        val data = all.joinToString("\n") { "[${tf.format(Date(it.time))}] ${it.who} via ${it.app}: ${it.text}" }
        val sys = "You are Apple Intelligence Priority Notifications. From the user's notifications pick only those that need attention: " +
            "people writing directly, questions, deadlines, calls, deliveries, security or bank alerts. Ignore ads, promos and news. " +
            "Give at most 5 short lines in the form 'who: what and why it matters'. If nothing is important, say so in one sentence. " +
            "Reply in ${if (ru) "Russian" else "English"}, plain text, no markdown."
        val res = ai(ctx, data, sys)
        if (res == null || res.isBlank()) {
            val msgs = all.filter { it.msg }.takeLast(5)
            if (msgs.isEmpty()) return if (res == null) Reply(Assistant.NO_KEY) else failReply(ru)
            return Reply(msgs.joinToString("\n") { "${it.who}: ${it.text}" })
        }
        return Reply(res)
    }

    // ------------------------------------------------------------------ Image Playground

    private val drawRe = Regex("(?i)^(?:нарисуй|нарисовать|draw)\\s+(?:мне\\s+)?(.+)$")
    private val makeImgRe = Regex(
        "(?i)^(?:сгенерируй|создай|сделай|придумай|generate|create|make)\\s+(?:мне\\s+)?" +
            "(?:картинку|картину|изображение|рисунок|иллюстрацию|арт|стикер|аватарку|обои|логотип|постер|image|picture|illustration|drawing|sticker|wallpaper|logo|poster|art)" +
            "\\s*(?:с|про|на тему|где|of|with|about)?\\s*(.*)$"
    )

    private fun download(url: String): Pair<ByteArray, String>? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 50000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
        try {
            val type = c.contentType ?: ""
            if (c.responseCode in 200..299 && type.startsWith("image")) c.inputStream.use { it.readBytes() } to type else null
        } finally { c.disconnect() }
    } catch (e: Exception) { null }

    private fun saveToGallery(ctx: Context, bytes: ByteArray, mime: String): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null
        val ext = if (mime.contains("png")) "png" else if (mime.contains("webp")) "webp" else "jpg"
        val name = "Siri_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + "." + ext
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime.substringBefore(';').ifBlank { "image/jpeg" })
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Siri")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return null
        return try {
            val out = r.openOutputStream(uri) ?: throw IllegalStateException("no stream")
            out.use { it.write(bytes) }
            v.clear()
            v.put(MediaStore.Images.Media.IS_PENDING, 0)
            r.update(uri, v, null, null)
            uri
        } catch (e: Exception) {
            try { r.delete(uri, null, null) } catch (_: Exception) {}
            null
        }
    }

    private fun openImage(ctx: Context, uri: Uri): Boolean = try {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/*")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        (Foreground.get() ?: ctx).startActivity(i)
        true
    } catch (e: Exception) { false }

    suspend fun image(ctx: Context, q: String, ru: Boolean): Reply? {
        val desc = (drawRe.find(q)?.groupValues?.get(1) ?: makeImgRe.find(q)?.groupValues?.get(1))?.trim()?.trimEnd('.', '!') ?: return null
        if (desc.length < 2) return Reply(tr(ru, "Что нарисовать? Например: «нарисуй кота-космонавта».", "What should I draw? For example: 'draw an astronaut cat'."))
        if (Build.VERSION.SDK_INT < 29) return Reply(tr(ru, "Для картинок нужен Android 10 или новее.", "Images need Android 10 or newer."))

        // Генератору лучше давать английское описание; если есть ключ ИИ, переводим и уточняем стиль
        var prompt = desc
        if (Prefs.key(ctx).isNotBlank()) {
            val en = ai(ctx, desc, "Turn the user's idea into one short, vivid English prompt for an image generator, keeping any requested style. Return only the prompt.")
            if (!en.isNullOrBlank()) prompt = en.trim().trim('"')
        }
        val seed = (System.currentTimeMillis() % 100000).toInt()
        val url = "https://image.pollinations.ai/prompt/" + URLEncoder.encode(prompt, "UTF-8").replace("+", "%20") +
            "?width=1024&height=1024&nologo=true&seed=$seed"
        val got = withContext(Dispatchers.IO) { download(url) }
            ?: return Reply(tr(ru, "Не получилось создать картинку: сервис не ответил. Проверь интернет и попробуй ещё раз.", "I couldn't create the image: the service didn't respond. Check your connection and try again."))
        val uri = withContext(Dispatchers.IO) { saveToGallery(ctx, got.first, got.second) }
            ?: return Reply(tr(ru, "Картинку создала, но не смогла сохранить в галерею.", "I made the image but couldn't save it to the gallery."))
        val opened = openImage(ctx, uri)
        return Reply(
            tr(ru, "Готово: «$desc». Картинка сохранена в галерее (папка Siri)${if (opened) " и открыта" else ""}.",
                "Done: \"$desc\". The image is saved in your gallery (Siri folder)${if (opened) " and opened" else ""}."),
            speech = tr(ru, "Готово, картинка в галерее.", "Done, the image is in your gallery.")
        )
    }
}
