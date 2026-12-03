// What the plugin does with each conversation. No Android or Discord dependencies, so it can be tested
// on a computer. Keep in step with the desktop version (Translate4you on PC: index.tsx).
package com.github.sneal4you.translate4you

import java.util.Locale

// Not enums: the compiler adds `entries` to enums, which Discord's old Kotlin library doesn't have.

/** What the user chose for a chat; [AUTO] follows the detected language. */
sealed class ChannelMode {
    object AUTO : ChannelMode()

    object ON : ChannelMode()

    object OFF : ChannelMode()
}

sealed class OutgoingKind {
    object SEND : OutgoingKind()

    object EDIT : OutgoingKind()

    /** The message added to a forward, which is sent even if it can't be translated. */
    object FORWARD : OutgoingKind()
}

sealed class Outgoing {
    object Unchanged : Outgoing()

    class Replaced(val text: String) : Outgoing()

    object Cancelled : Outgoing()
}

/** [text] replaces the message's own text (null leaves it) and [label] is the tag after it (null for none). */
class MessageView(val text: String?, val label: String?)

/**
 * A message being sent or saved that may have to wait for its translation. [replace] puts the translation in
 * place of what was typed, [resume] lets Discord carry on after waiting and [refuse] tells the chat box it was not
 * sent, so it keeps the text.
 */
class Held(val replace: (String) -> Unit, val resume: () -> Unit, val refuse: () -> Unit)

/** What the engine needs from the app. Everything is called on the main thread unless noted. */
interface EngineHost {
    val myId: Long
    val myLanguage: String
    val fallbackLanguage: String

    fun channelMode(channelId: Long): ChannelMode

    fun setChannelMode(channelId: Long, mode: ChannelMode)

    /** The channel's loaded messages, oldest first. */
    fun messages(channelId: Long): List<ChatMessage>

    fun isViewingHistory(channelId: Long): Boolean

    fun isDirectMessage(channelId: Long): Boolean

    fun maxMessageLength(): Int

    /** Asks the translation service. Blocking; called from [background] work. */
    fun request(text: String, source: String, target: String): Translation

    /** Translates the lines of a message. Called from [background] work. */
    fun runLines(tasks: List<() -> TranslatedLine>): List<TranslatedLine>

    fun background(task: () -> Unit)

    fun main(task: () -> Unit)

    /** Runs [task] on the main thread after a delay; the returned function cancels it. */
    fun later(delayMillis: Long, task: () -> Unit): () -> Unit

    fun now(): Long

    fun languageName(code: String): String

    fun refreshMessage(messageId: Long)

    fun refreshChannel(channelId: Long)

    fun refreshAll()

    fun toast(text: String)

    fun logError(message: String, error: Throwable)
}

private const val MAX_ATTEMPTS = 3
private const val RETRY_DELAY = 60_000L
private const val RESEND_WINDOW = 15_000L

// A /translate result is sent right away; later, the same text is treated as any other.
private const val MARK_WINDOW = 30_000L
private const val CACHE_SIZE = 2000
private const val SENT_SIZE = 500

// Normal messages, replies and command replies; not system notices.
private val textTypes = intArrayOf(0, 19, 20, 23)

private fun messageKey(messageId: Long, content: String) = "$messageId\n$content"

private fun sentKey(channelId: Long, content: String) = "$channelId\n${content.trim()}"

private fun <V> remember(map: LinkedHashMap<String, V>, key: String, value: V, max: Int = CACHE_SIZE) {
    map.remove(key)
    map[key] = value
    if (map.size > max) map.remove(map.keys.iterator().next())
}

private fun reason(error: Throwable) = (error as? TranslationException)?.message?.let { " ($it)" }.orEmpty()

class ConversationEngine(private val host: EngineHost) {
    private class Failure(val attempts: Int, val retryAt: Long)

    private class SentOriginal(val original: String, val target: String)

    private class Evaluation(val missing: List<SampleEntry>, val othersWrote: Boolean)

    /** The language decided for each conversation. */
    private val languages = HashMap<Long, String>()

    /** The service's answer about the language of each doubtful message. */
    private val detections = LinkedHashMap<String, String?>()
    private val translations = LinkedHashMap<String, Translation>()
    private val inFlight = HashMap<String, MutableList<(Throwable?) -> Unit>>()
    private val failures = HashMap<String, Failure>()
    private val timers = HashSet<() -> Unit>()

    /** Choices made by hand for a message: true shows the translation, false the original. */
    private val manual = HashMap<Long, Boolean>()

    /** What you typed, by the text that was actually sent; null if two different texts gave the same one. */
    private val sentOriginals = LinkedHashMap<String, SentOriginal?>()
    private val warnedChannels = HashSet<Long>()
    private val queuedDetections = HashSet<Long>()

    /** Sends and edits waiting for their translation. */
    private val waiting = HashSet<String>()

    /** Texts that are already translated, with when they were marked. */
    private val marked = HashMap<String, Long>()
    private var blockedKey = ""
    private var blockedAt = 0L
    private var generation = 0

    private val requester = Requester { text, source, target -> host.request(text, source, target) }

    /** Forgets everything learned, after a settings change. */
    fun reset() {
        generation++
        timers.toList().forEach { it() }
        timers.clear()
        languages.clear()
        detections.clear()
        translations.clear()
        inFlight.clear()
        failures.clear()
        manual.clear()
        sentOriginals.clear()
        warnedChannels.clear()
        queuedDetections.clear()
        blockedKey = ""
        host.refreshAll()
    }

    // ---------- Requests ----------

    private fun canTry(key: String): Boolean {
        val failure = failures[key] ?: return true
        return failure.attempts < MAX_ATTEMPTS && host.now() >= failure.retryAt
    }

    private fun noteFailure(key: String, retry: () -> Unit) {
        val attempts = (failures[key]?.attempts ?: 0) + 1
        val delay = attempts * RETRY_DELAY
        failures[key] = Failure(attempts, host.now() + delay)
        if (attempts >= MAX_ATTEMPTS) return
        var cancel: (() -> Unit)? = null
        val scheduled = host.later(delay + 500) {
            timers.remove(cancel)
            retry()
        }
        cancel = scheduled
        timers.add(scheduled)
    }

    /** One request at a time for each key; if it fails it is retried later. [done] gets the error, if any. */
    private fun <T> once(key: String, work: () -> T, apply: (T) -> Unit, retry: () -> Unit, done: (Throwable?) -> Unit) {
        val waiting = inFlight[key]
        if (waiting != null) {
            waiting.add(done)
            return
        }
        val waiters = arrayListOf(done)
        inFlight[key] = waiters
        val started = generation
        host.background {
            var result: T? = null
            var error: Throwable? = null
            try {
                result = work()
            } catch (e: Throwable) {
                error = e
            }
            host.main {
                val failure = error
                if (started == generation) {
                    inFlight.remove(key)
                    if (failure == null) {
                        failures.remove(key)
                        @Suppress("UNCHECKED_CAST")
                        apply(result as T)
                    } else {
                        host.logError("El servicio de traducción no ha respondido", failure)
                        noteFailure(key, retry)
                    }
                }
                for (waiter in waiters) waiter(failure)
            }
        }
    }

    // ---------- The language of a conversation ----------

    fun language(channelId: Long) = languages[channelId]

    /** The language what you send in this chat is translated into, or null if the chat isn't translated. */
    fun target(channelId: Long): String? {
        val mode = host.channelMode(channelId)
        if (mode == ChannelMode.OFF) return null
        val foreign = languages[channelId]?.takeIf { !sameLanguage(it, host.myLanguage) }
        return if (mode == ChannelMode.ON) foreign ?: host.fallbackLanguage else foreign
    }

    fun isActive(channelId: Long) = target(channelId) != null

    /** The short text of the chat's button. */
    fun badge(channelId: Long): String {
        val text = target(channelId)
            ?: if (host.channelMode(channelId) == ChannelMode.OFF) "off" else languages[channelId] ?: "?"
        return text.substringBefore('-').uppercase(Locale.ROOT)
    }

    fun toggleChannel(channelId: Long) {
        val next = when {
            host.channelMode(channelId) != ChannelMode.AUTO -> ChannelMode.AUTO
            target(channelId) != null -> ChannelMode.OFF
            else -> ChannelMode.ON
        }
        host.setChannelMode(channelId, next)
        host.refreshChannel(channelId)
        detectChannel(channelId)
        val target = target(channelId)
        val how = if (next == ChannelMode.AUTO) " (automático)" else ""
        host.toast(
            if (target != null) "Este chat se traduce: envías en ${host.languageName(target)}$how" else "Este chat no se traduce$how",
        )
    }

    /** Recalculates the language with what is already known and returns the messages still to be asked about. */
    private fun evaluate(channelId: Long): Evaluation {
        val previous = languages[channelId]
        // Looking at old history doesn't change a language already decided.
        if (previous != null && host.isViewingHistory(channelId)) return Evaluation(emptyList(), true)
        val sample = buildSample(host.messages(channelId), host.myId, host.isDirectMessage(channelId))
        val votes = ArrayList<Vote>()
        val missing = ArrayList<SampleEntry>()
        for (entry in sample.entries) {
            var language = localLanguage(entry.text)
            if (language == null && needsDetection(entry.text)) {
                val key = messageKey(entry.id, entry.content)
                if (detections.containsKey(key)) language = acceptDetection(detections[key], entry.text) else missing.add(entry)
            }
            if (language != null) votes.add(Vote(language, entry.letters, entry.weight, entry.fromOthers))
        }
        val language = chooseLanguage(votes, sample.othersWrote, previous)
        if (language != null && language != previous) {
            languages[channelId] = language
            host.refreshChannel(channelId)
        }
        return Evaluation(missing, sample.othersWrote)
    }

    /** Decides the conversation's language, asking the service only about doubtful messages. */
    fun detectChannel(channelId: Long, force: Boolean = false, done: () -> Unit = {}) {
        if (host.channelMode(channelId) == ChannelMode.OFF) {
            done()
            return
        }
        val pending = evaluate(channelId).missing.filter {
            val key = "d" + messageKey(it.id, it.content)
            force || inFlight.containsKey(key) || canTry(key)
        }
        if (pending.isEmpty()) {
            done()
            return
        }
        var left = pending.size
        val myLanguage = host.myLanguage
        for (entry in pending) {
            val key = messageKey(entry.id, entry.content)
            once(
                "d$key",
                { host.request(entry.text, "auto", myLanguage).source },
                { source ->
                    remember(detections, key, source)
                    evaluate(channelId)
                },
                { detectChannel(channelId) },
            ) {
                if (--left == 0) done()
            }
        }
    }

    /** Once a chat's language is known, a screen full of messages only needs to re-check it once. */
    private fun detectSoon(channelId: Long) {
        if (!languages.containsKey(channelId)) {
            detectChannel(channelId)
        } else if (queuedDetections.add(channelId)) {
            host.main {
                queuedDetections.remove(channelId)
                detectChannel(channelId)
            }
        }
    }

    // ---------- Messages ----------

    fun isTranslatable(message: ChatMessage) =
        message.id != 0L && message.authorId != 0L && message.type in textTypes && countLetters(message.content) > 0

    private fun sentFor(message: ChatMessage) =
        if (message.authorId == host.myId) sentOriginals[sentKey(message.channelId, message.content)] else null

    fun view(message: ChatMessage): MessageView {
        val unchanged = MessageView(null, null)
        if (!isTranslatable(message)) return unchanged
        val target = target(message.channelId)
        val choice = manual[message.id]
        if (choice == null && target == null) return unchanged
        val show = choice ?: true
        val myLanguage = host.myLanguage

        // Your own translated sends are shown with exactly what you typed.
        val sent = sentFor(message)
        if (sent != null) {
            return if (show) MessageView(sent.original, "($myLanguage → ${sent.target})") else MessageView(null, "(ver mi texto)")
        }

        val entry = translations[messageKey(message.id, message.content)] ?: return unchanged
        if (!isUsefulTranslation(entry, message.content, myLanguage, if (choice == true) null else target)) return unchanged
        return if (show) MessageView(entry.text, "(${entry.source ?: "?"} → $myLanguage)") else MessageView(null, "(ver traducción)")
    }

    /** Asks for whatever is needed to show a message: the chat's language and, if needed, its translation. */
    fun requestFor(message: ChatMessage) {
        if (!isTranslatable(message)) return
        detectSoon(message.channelId)
        val choice = manual[message.id]
        if (!(choice ?: (target(message.channelId) != null))) return
        if (sentFor(message) != null) return
        val text = meaningfulText(message.content)
        if (text.isEmpty()) return
        val local = localLanguage(text)
        if (choice != true && local != null && sameLanguage(local, host.myLanguage)) return
        if (!canTry("t" + messageKey(message.id, message.content))) return
        ensureTranslation(message)
    }

    private fun ensureTranslation(message: ChatMessage, done: (Throwable?) -> Unit = {}) {
        val key = messageKey(message.id, message.content)
        if (translations.containsKey(key)) {
            done(null)
            return
        }
        val myLanguage = host.myLanguage
        val content = message.content
        once(
            "t$key",
            { translateProtected(content, "auto", myLanguage, requester, host::runLines) },
            { result ->
                remember(translations, key, result)
                host.refreshMessage(message.id)
            },
            { host.refreshMessage(message.id) },
            done,
        )
    }

    /** Switches a message between its translation and its original, translating it if needed. */
    fun toggleMessage(message: ChatMessage) {
        val show = view(message).text == null
        manual[message.id] = show
        host.refreshMessage(message.id)
        if (!show || sentFor(message) != null) return
        failures.remove("t" + messageKey(message.id, message.content))
        ensureTranslation(message) { error ->
            if (error != null) {
                manual.remove(message.id)
                host.toast("No se ha podido traducir el mensaje" + reason(error))
            } else if (view(message).text == null) {
                host.toast("Este mensaje ya está en ${host.languageName(host.myLanguage)}")
            }
            host.refreshMessage(message.id)
        }
    }

    // ---------- Sending ----------

    /** Marks a text that is already translated, so sending it right away doesn't translate it again. */
    fun markTranslated(content: String) {
        marked[content] = host.now()
    }

    /** True when Discord must not carry on with this send: it waits for its translation, or was refused. */
    fun interceptSend(channelId: Long, content: String, held: Held): Boolean {
        val since = marked.remove(content)
        if (since != null && host.now() - since < MARK_WINDOW) return false
        return intercept(channelId, content, OutgoingKind.SEND, "$channelId\n$content", held) { shouldHold(channelId, content) }
    }

    /** Like [interceptSend], for saving an edit of [message]. */
    fun interceptEdit(message: ChatMessage, content: String, held: Held): Boolean =
        intercept(message.channelId, content, OutgoingKind.EDIT, "${message.id}\n$content", held) {
            shouldHoldEdit(message.channelId, message.id, content, message.content)
        }

    private fun intercept(
        channelId: Long,
        content: String,
        kind: OutgoingKind,
        key: String,
        held: Held,
        needed: () -> Boolean,
    ): Boolean {
        // A second tap while it is being translated.
        if (key in waiting) return true
        if (!needed()) return false
        waiting.add(key)
        // The answer can arrive before translateOutgoing returns: then Discord just carries on.
        var returned = false
        var immediate: Outgoing? = null
        translateOutgoing(channelId, content, kind) { outcome ->
            if (!returned) {
                immediate = outcome
            } else {
                waiting.remove(key)
                if (outcome == Outgoing.Cancelled) {
                    held.refuse()
                } else {
                    if (outcome is Outgoing.Replaced) held.replace(outcome.text)
                    held.resume()
                }
            }
        }
        returned = true
        val outcome = immediate ?: return true
        waiting.remove(key)
        if (outcome == Outgoing.Cancelled) {
            held.refuse()
            return true
        }
        if (outcome is Outgoing.Replaced) held.replace(outcome.text)
        return false
    }

    private fun canBeTranslated(channelId: Long, content: String) =
        meaningfulText(content).isNotEmpty() && !isBotCommand(content) && host.channelMode(channelId) != ChannelMode.OFF

    /** False when [content] can be sent right away as it is. Otherwise hold it and call [translateOutgoing]. */
    fun shouldHold(channelId: Long, content: String): Boolean {
        if (!canBeTranslated(channelId, content)) return false
        if (!languages.containsKey(channelId)) return true
        detectChannel(channelId)
        return target(channelId) != null
    }

    /** Like [shouldHold], for saving an edit of a message whose text was [previous]. */
    fun shouldHoldEdit(channelId: Long, messageId: Long, content: String, previous: String?): Boolean {
        if (content == previous) return false
        manual.remove(messageId)
        return shouldHold(channelId, content)
    }

    /** Works out what to send in place of [content]. [done] is called on the main thread, maybe right away. */
    fun translateOutgoing(channelId: Long, content: String, kind: OutgoingKind, done: (Outgoing) -> Unit) {
        if (!canBeTranslated(channelId, content)) {
            done(Outgoing.Unchanged)
            return
        }
        // With the language decided there is no waiting; without it there is, and what failed is retried.
        if (languages.containsKey(channelId)) {
            detectChannel(channelId)
            translateFor(channelId, content, kind, done)
        } else {
            detectChannel(channelId, true) { translateFor(channelId, content, kind, done) }
        }
    }

    private fun translateFor(channelId: Long, content: String, kind: OutgoingKind, done: (Outgoing) -> Unit) {
        val target = target(channelId)
        if (target == null) {
            done(if (languages.containsKey(channelId)) Outgoing.Unchanged else sendUndetected(channelId, content, kind))
            return
        }
        val myLanguage = host.myLanguage
        val limit = host.maxMessageLength()
        host.background {
            var translated: String? = null
            var error: Throwable? = null
            try {
                if (needsOutgoingTranslation(content, myLanguage, target, requester)) {
                    translated = translateProtected(content, myLanguage, target, requester, host::runLines).text
                }
            } catch (e: Throwable) {
                error = e
            }
            host.main {
                val failure = error
                val text = translated
                done(
                    when {
                        failure != null -> {
                            host.logError("No se pudo traducir lo que se iba a enviar", failure)
                            fail("No se ha podido traducir" + reason(failure), kind)
                        }
                        text == null || sameText(text, content) -> Outgoing.Unchanged
                        text.length > limit -> fail("La traducción supera el límite de Discord, divide el mensaje", kind)
                        else -> {
                            if (kind != OutgoingKind.EDIT) rememberSent(channelId, text, content, target)
                            Outgoing.Replaced(text)
                        }
                    },
                )
            }
        }
    }

    private fun rememberSent(channelId: Long, sent: String, original: String, target: String) {
        val key = sentKey(channelId, sent)
        val previous = sentOriginals[key]
        val ambiguous = sentOriginals.containsKey(key) && (previous == null || previous.original != original)
        remember(sentOriginals, key, if (ambiguous) null else SentOriginal(original, target), SENT_SIZE)
    }

    private fun fail(problem: String, kind: OutgoingKind): Outgoing {
        val outcome = when (kind) {
            OutgoingKind.FORWARD -> "el comentario se envía sin traducir"
            OutgoingKind.EDIT -> "el mensaje no se ha guardado"
            OutgoingKind.SEND -> "el mensaje no se ha enviado"
        }
        host.toast("$problem: $outcome")
        return if (kind == OutgoingKind.FORWARD) Outgoing.Unchanged else Outgoing.Cancelled
    }

    /** The chat has no known language: send as it is with a warning; if asking failed, a second try is needed. */
    private fun sendUndetected(channelId: Long, content: String, kind: OutgoingKind): Outgoing {
        val evaluation = evaluate(channelId)
        val failed = evaluation.missing.any { failures.containsKey("d" + messageKey(it.id, it.content)) }
        if (failed && kind != OutgoingKind.FORWARD) {
            val key = "$channelId\n$content"
            if (blockedKey == key && host.now() - blockedAt < RESEND_WINDOW) return Outgoing.Unchanged
            blockedKey = key
            blockedAt = host.now()
            host.toast("No se ha podido detectar el idioma del chat. Pulsa enviar otra vez para enviarlo sin traducir")
            return Outgoing.Cancelled
        }
        if (evaluation.othersWrote && warnedChannels.add(channelId)) {
            host.toast("Idioma de este chat sin detectar: se envía sin traducir (puedes forzarlo con el botón de traducir)")
        }
        return Outgoing.Unchanged
    }
}
