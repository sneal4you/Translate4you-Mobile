// How the language of a message and of a conversation is decided. No Android or Discord dependencies,
// so it can be tested on a computer. Keep in step with the desktop version (Translate4you on PC: core.ts).
package com.github.sneal4you.translate4you

import java.util.Locale
import java.util.regex.Matcher
import java.util.regex.Pattern

// Not kotlin.text.Regex (nor ranges with step): on the phone Discord's own trimmed copies of those classes are
// loaded, which lack some of their methods. java.util.regex is always complete.
internal fun pattern(regex: String, ignoreCase: Boolean = false): Pattern =
    Pattern.compile(regex, if (ignoreCase) Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE else 0)

internal fun Pattern.replaceAll(text: CharSequence, replacement: String): String = matcher(text).replaceAll(replacement)

/** Replaces each match with what [transform] returns, taken literally. */
internal inline fun Pattern.replaceEach(text: CharSequence, transform: (Matcher) -> String): String {
    val matcher = matcher(text)
    val out = StringBuffer()
    while (matcher.find()) matcher.appendReplacement(out, Matcher.quoteReplacement(transform(matcher)))
    matcher.appendTail(out)
    return out.toString()
}

internal fun Pattern.containsMatchIn(text: CharSequence) = matcher(text).find()

/** The text of every match. */
internal fun Pattern.values(text: CharSequence): List<String> {
    val matcher = matcher(text)
    val found = ArrayList<String>()
    while (matcher.find()) found.add(matcher.group())
    return found
}

/** Like Kotlin's split: keeps empty pieces, also at the end. */
internal fun Pattern.splitAll(text: CharSequence): List<String> = split(text, -1).toList()

class Translation(val text: String, val source: String?)

fun interface Requester {
    fun request(text: String, source: String, target: String): Translation
}

/** A failure with a short reason worth showing to the user. */
class TranslationException(message: String) : Exception(message)

class ChatMessage(val id: Long, val channelId: Long, val type: Int, val content: String, val authorId: Long, val authorBot: Boolean)

class SampleEntry(val id: Long, val content: String, val text: String, val letters: Int, val weight: Double, val fromOthers: Boolean)

class Sample(val entries: List<SampleEntry>, val othersWrote: Boolean)

class Vote(val language: String, val letters: Int, val weight: Double, val fromOthers: Boolean)

/** Parts of a line that are never translated: links, code, emojis, mentions, commands and timestamps. */
private const val INLINE_TOKENS =
    """\[[^\]\n]*\]\(<?https?://[^\s)>]+>?\)|`[^`\n]+`|<a?:\w+:\d+>|<(?:@[!&]?|#)\d+>|</[^<>:]+:\d+>""" +
        """|<t:-?\d+(?::[tTdDfFR])?>|<id:[\w-]+>|<https?://[^\s>]+>|https?://\S+|@everyone\b|@here\b"""

internal val inlineTokens = pattern(INLINE_TOKENS)

private val protectedText = pattern("""```[\s\S]*?```|\|\||""" + INLINE_TOKENS)

// Laughter and chat abbreviations: they say nothing about the language and translate badly ("jaja" -> "eggs").
private val noise = pattern(
    """^(?:a?(?:ja|je|ji|ha|he){2,}[hj]?|js(?:js)+|kk+|lol+|lmao+|xd+|gg(?:wp)?|wp|np|ty|thx|brb|idk|afk|omg|wtf|mdr|ptdr)$""",
    ignoreCase = true,
)

private val botCommand = pattern("""^\s*[!./$?][a-z]""", ignoreCase = true)
private val spaces = pattern("""[\s\p{Z}]+""")
private val notLetters = pattern("""\P{L}""")
private val spacesAndPunctuation = pattern("""[\s\p{Z}\p{P}]""")
private val wordPattern = pattern("""[\p{L}']+""")
private val stretchedLetter = pattern("""(\p{L})\1{2,}""")

private fun codePoints(text: String, action: (Int) -> Unit) {
    var index = 0
    while (index < text.length) {
        val point = Character.codePointAt(text, index)
        action(point)
        index += Character.charCount(point)
    }
}

fun countLetters(text: String): Int {
    var count = 0
    codePoints(text) { if (Character.isLetter(it)) count++ }
    return count
}

/** [text] without protected elements and laughter: what actually shows a language. */
fun meaningfulText(text: String): String =
    spaces.splitAll(protectedText.replaceAll(text, " "))
        .filter { word ->
            val letters = notLetters.replaceAll(word, "")
            letters.isNotEmpty() && !noise.matcher(letters).matches()
        }
        .joinToString(" ")

fun isBotCommand(text: String) = botCommand.containsMatchIn(text)

private fun baseCode(code: String) = code.substringBefore('-').lowercase(Locale.ROOT)

fun sameLanguage(a: String, b: String) = baseCode(a) == baseCode(b)

private fun squash(text: String) = spacesAndPunctuation.replaceAll(text.lowercase(Locale.ROOT), "")

/** Equal apart from case, spaces and punctuation. */
fun sameText(a: String, b: String) = squash(a) == squash(b)

// ---------- Recognising Spanish and English locally ----------

private fun words(list: String) = spaces.splitAll(list).filter { it.isNotEmpty() }.toHashSet()

// Google gets short slang wrong ("ok" or "toy" -> English, "na aki" -> Tagalog), so Spanish and English
// are recognised here. Nearly unambiguous words are worth 2 and ambiguous ones 1; 2 points are needed.
private val spanishWords = words(
    """qué cómo dónde cuándo estoy estás estáis estas está tengo tienes tiene tenemos puedo puedes podemos
    quiero quieres hola holi gracias vale tío tio tía ahora muy hay oye aquí aki ahí allí weno wey güey órale orale
    ahorita chido joder hostia ostia coño porfa porfi ayuda bueno buena buenas buenos eres luego también tambien tmb vienes
    voy necesito alguien nadie buah jolin guay mola flipas chaval chavales sí sé sisi ke listo pero pq xq vamos hago
    haces hacemos funciona funcionan arranca pásame pasame""",
)
private val weakSpanishWords = words(
    """que q k el los las una un por para con como esto esta eso ese bien yo todo todos nada algo
    hoy claro venga pues pos entonces mira dale ni pa na va vamo gente nos mi tu sus del al lo le te se más mas menos
    mucho poco tan así asi solo siempre nunca antes después despues todavía todavia casi genial perfecto soy porque
    ver ase aqui ahi alli toy tas tal dise dises sii dime dimelo dímelo pasa hace hacer""",
)
private val englishWordList = words(
    """the you your you're youre i'm i'll i've it's that's what's there's let's we're you'll don't dont
    doesn't can't cant won't didn't isn't aren't wasn't haven't what this that with have has would could should they them
    their because there please pls thanks hello anyone someone gonna wanna gotta lemme lmk wsg ight yeah yep nope hey
    sure how why when where who does did yes""",
)
private val weakEnglishWords = words(
    """i is it to of and are was were be been will my we not just like for but so get got know
    think want need help now later today tomorrow night guys good great wait u ur can do here see back im nah fam hi""",
)

// Words from similar languages: if any shows up, Google decides.
private val otherLanguageWords = words(
    """je j'ai c'est pas suis avec vous nous mais très tres bonjour merci salut ça aussi moi toi ouais quoi
    não nao você voce vc vcs obrigado obrigada então entao muito isso tudo eu meu minha uma valeu jogar hoje oi né
    ciao sono perché perche anche questo quello sì della nella stasera vieni
    ich nicht und auch nein danke bitte hallo heute weiß wie ist ik niet een het
    amb però gràcies això molt avui doncs""",
)

internal class LanguageScores(val es: Int, val en: Int, val englishCount: Int, val other: Boolean)

internal fun languageScores(text: String): LanguageScores {
    val found = wordPattern.values(text.lowercase(Locale.ROOT).replace('’', '\''))
        .map { stretchedLetter.replaceAll(it, "\$1") } // "holaaa" -> "hola"
        .toHashSet()
    var es = if (text.indexOf('¿') >= 0 || text.indexOf('¡') >= 0) 2 else 0
    var en = 0
    var englishCount = 0
    var other = false
    for (word in found) {
        if (word in otherLanguageWords) other = true
        es += if (word in spanishWords || word.indexOf('ñ') >= 0) 2 else if (word in weakSpanishWords) 1 else 0
        val points = if (word in englishWordList) 2 else if (word in weakEnglishWords) 1 else 0
        en += points
        if (points > 0) englishCount++
    }
    return LanguageScores(es, en, englishCount, other)
}

/** "es" or "en" when the text clearly is; null when Google has to be asked. */
fun localLanguage(text: String): String? {
    val scores = languageScores(text)
    return when {
        scores.other -> null
        scores.es >= 2 && scores.es > scores.en -> "es"
        scores.en >= 2 && scores.en > scores.es -> "en"
        else -> null
    }
}

// ---------- The language of a conversation ----------

// Anything outside this list is usually Google mistaking slang for a rare language.
private val plausibleLanguages = words("en es fr de it pt nl ca gl pl ru uk tr sv no nb da fi el cs ro hu ar he iw zh ja ko th")
private val nonLatinLanguages = words("ru uk el ar he iw zh ja ko th")

// Google mistakes short Spanish sentences for these.
private val spanishLookalikes = words("pt gl ca it")
private const val MIN_LOOKALIKE_LETTERS = 30

// A shorter Latin text is not looked up (the answer isn't reliable), unless it has words from another language.
private const val MIN_DETECTION_LETTERS = 10
private const val MIN_OTHER_LETTERS = 4

// Checked by range because regular expression script names differ between Android and desktop Java.
private fun isLatin(point: Int) =
    point in 0x41..0x5A || point in 0x61..0x7A || point == 0xAA || point == 0xBA || point in 0xC0..0x2AF ||
        point in 0x1D00..0x1DBF || point in 0x1E00..0x1EFF || point in 0x2C60..0x2C7F || point in 0xA720..0xA7FF ||
        point in 0xAB30..0xAB6F || point in 0xFF21..0xFF3A || point in 0xFF41..0xFF5A

private fun mostlyNonLatin(text: String): Boolean {
    var letters = 0
    var latin = 0
    codePoints(text) {
        if (Character.isLetter(it)) {
            letters++
            if (isLatin(it)) latin++
        }
    }
    return latin * 2 < letters
}

fun needsDetection(text: String): Boolean {
    if (localLanguage(text) != null) return false
    val minimum = when {
        mostlyNonLatin(text) -> 2
        languageScores(text).other -> MIN_OTHER_LETTERS
        else -> MIN_DETECTION_LETTERS
    }
    return countLetters(text) >= minimum
}

/** Google's answer about the language of a message, or null if it isn't believable for that text. */
fun acceptDetection(detected: String?, text: String): String? {
    if (detected.isNullOrEmpty()) return null
    val code = baseCode(detected)
    return detected.takeIf { code in plausibleLanguages && (code in nonLatinLanguages) == mostlyNonLatin(text) }
}

/**
 * The recent messages that show which language is being spoken, oldest first. Other people's count most;
 * yours weigh half and bots only count when there is nobody else.
 */
fun buildSample(messages: List<ChatMessage>, myId: Long, botIsPartner: Boolean = false): Sample {
    val people = ArrayList<SampleEntry>()
    val mine = ArrayList<SampleEntry>()
    val bots = ArrayList<SampleEntry>()
    var index = messages.size - 1
    while (index >= 0 && index >= messages.size - 60 && people.size < 10) {
        val message = messages[index--]
        // Only normal messages and replies.
        if (message.type != 0 && message.type != 19) continue
        val text = meaningfulText(message.content).take(300)
        val letters = countLetters(text)
        if (letters < 2) continue
        val own = message.authorId == myId
        val list = if (own) mine else if (message.authorBot && !botIsPartner) bots else people
        if (list !== people && list.size >= (if (own) 4 else 6)) continue
        list.add(SampleEntry(message.id, message.content, text, letters, if (own) 0.5 else 1.0, !own))
    }
    val used: List<SampleEntry> = if (people.isNotEmpty() || mine.isNotEmpty()) people + mine else bots
    val order = HashMap<Long, Int>()
    messages.forEachIndexed { position, message -> order[message.id] = position }
    return Sample(used.sortedBy { order[it.id] ?: 0 }, people.isNotEmpty())
}

private class Tally(val language: String) {
    var score = 0.0
    var count = 0
    var letters = 0
    var last = 0
}

/**
 * The conversation's language by majority of messages, so one pasted text can't change it.
 * [votes] go from oldest to newest and [previous] is what had been decided so far.
 */
fun chooseLanguage(votes: List<Vote>, othersWrote: Boolean, previous: String?): String? {
    // If others have written but nothing of theirs shows the language, your messages don't decide for them.
    if (othersWrote && votes.none { it.fromOthers }) return previous
    val tallies = LinkedHashMap<String, Tally>()
    votes.forEachIndexed { index, vote ->
        val tally = tallies.getOrPut(baseCode(vote.language)) { Tally(vote.language) }
        tally.score += vote.weight
        tally.count++
        tally.letters = maxOf(tally.letters, vote.letters)
        tally.last = index
    }
    val candidates = tallies.filter { (code, tally) ->
        code !in spanishLookalikes || tally.count >= 2 || tally.letters >= MIN_LOOKALIKE_LETTERS
    }.values
    if (candidates.isEmpty()) return previous
    var best = 0.0
    for (tally in candidates) best = maxOf(best, tally.score)
    val tied = candidates.filter { it.score == best }
    val kept = if (previous == null) null else tied.firstOrNull { sameLanguage(it.language, previous) }
    return (kept ?: tied.sortedByDescending { it.last }.first()).language
}

// ---------- Whether to translate ----------

// A shorter message is only translated when Google detects the conversation's language.
private const val MIN_FREE_DETECTION_LETTERS = 12
private const val MIN_OUTGOING_DETECTION_LETTERS = 15

/**
 * Whether a message's translation is worth showing.
 * [expected] is the conversation's language; null when asked for by hand, where any language will do.
 */
fun isUsefulTranslation(translation: Translation, content: String, myLanguage: String, expected: String?): Boolean {
    val source = translation.source
    if (source != null && sameLanguage(source, myLanguage)) return false
    if (expected != null) {
        val original = meaningfulText(content)
        val local = localLanguage(original)
        if (local != null && sameLanguage(local, myLanguage)) return false
        if (source != null && !sameLanguage(source, expected) && countLetters(original) < MIN_FREE_DETECTION_LETTERS) return false
    }
    return !sameText(translation.text, content)
}

/** False when what you are sending is already in the target language: translating it "from Spanish" ruins it. */
fun needsOutgoingTranslation(content: String, myLanguage: String, target: String, request: Requester): Boolean {
    if (sameLanguage(target, myLanguage)) return false
    val text = meaningfulText(content)
    val scores = languageScores(text)
    // Some Spanish, even if only a part (e.g. an edit adding to something already sent in English).
    if (sameLanguage(myLanguage, "es") && scores.es >= 2 && !scores.other) return true
    if (sameLanguage(target, "en") && scores.es == 0 && scores.englishCount >= 2 && localLanguage(text) == "en") return false
    if (countLetters(text) < MIN_OUTGOING_DETECTION_LETTERS) return true
    val source = request.request(text, "auto", myLanguage).source
    return source.isNullOrEmpty() || !sameLanguage(source, target)
}
