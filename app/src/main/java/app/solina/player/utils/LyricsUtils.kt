package app.solina.player.utils

import android.os.Build
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.withLink
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.atilika.kuromoji.ipadic.Tokenizer
import net.sourceforge.pinyin4j.PinyinHelper
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType
import app.solina.player.data.rust.CoreEngines
import app.solina.player.data.model.Lyrics
import app.solina.player.data.model.SyncedLine
import app.solina.player.data.model.SyncedWord
import kotlinx.coroutines.flow.Flow
import timber.log.Timber

import java.lang.ref.SoftReference
import java.text.Normalizer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

object MultiLangRomanizer {
    @Volatile
    private var kuromojiTokenizerRef: SoftReference<Tokenizer>? = null
    private val kuromojiLock = Any()

    private fun getKuromojiTokenizer(): Tokenizer? {
        kuromojiTokenizerRef?.get()?.let { return it }
        return synchronized(kuromojiLock) {
            kuromojiTokenizerRef?.get()?.let { return@synchronized it }
            try {
                Thread.currentThread().contextClassLoader = MultiLangRomanizer::class.java.classLoader
                Tokenizer().also { kuromojiTokenizerRef = SoftReference(it) }
            } catch (e: Throwable) {
                Timber.e(e)
                null
            }
        }
    }

    fun trimMemory() {
        kuromojiTokenizerRef = null
    }

    fun isJapanese(text: String, entireLyricsHasKana: Boolean = false): Boolean {
        if (text.any { it in '\u3040'..'\u309F' || it in '\u30A0'..'\u30FF' }) return true
        
        return entireLyricsHasKana && text.any { it in '\u4E00'..'\u9FFF' }
    }
    fun isKorean(text: String) = text.any { it in '\uAC00'..'\uD7A3' }
    fun isHindi(text: String) = text.any { it in '\u0900'..'\u097F' }
    fun isPunjabi(text: String) = text.any { it in '\u0A00'..'\u0A7F' }
    fun isCyrillic(text: String) = text.any { it in '\u0400'..'\u04FF' }
    fun isChinese(text: String) = text.any { it in '\u4E00'..'\u9FFF' }

    fun isScriptThatNeedsRomanization(text: String): Boolean {
        return text.any { char ->
            val code = char.code
            code in 0x3040..0x309F ||
            code in 0x30A0..0x30FF ||
            code in 0x4E00..0x9FFF ||
            code in 0xAC00..0xD7A3 ||
            code in 0x0900..0x097F ||
            code in 0x0A00..0x0A7F ||
            code in 0x0400..0x04FF
        }
    }

    /**
     * Romanizes a single lyric line, or returns null when its script needs no romanization.
     * [entireLyricsHasKana] lets Han-only lines in Japanese lyrics use Japanese readings.
     */
    fun romanizeLine(line: String, entireLyricsHasKana: Boolean = false): String? {
        // Japanese (Kuromoji) and Chinese (pinyin) need dictionaries and stay
        // in Kotlin; Cyrillic/Korean/Hindi/Punjabi are Rust-only, with no
        // Kotlin fallback when the native engine is unavailable.
        val romanized = when {
            isJapanese(line, entireLyricsHasKana) -> romanizeJapanese(line)
            isChinese(line) -> romanizeChinese(line)
            else -> CoreEngines.romanizeLine(line)
        }
        return romanized?.capitalizeFirstLetter()?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun romanizeJapanese(japaneseText: String): String? {
        val tokenizer = getKuromojiTokenizer() ?: return null

        return try {
            val tokens = tokenizer.tokenize(japaneseText)

            val readings = mutableListOf<Triple<String, String, String>>()
            var i = 0
            while (i < tokens.size) {
                val token = tokens[i]
                val next  = tokens.getOrNull(i + 1)

                when {
                    token.surface == "一" && next?.surface == "人" -> {
                        readings += Triple("ヒトリ", "名詞", "一般"); i += 2; continue
                    }
                    token.surface == "二" && next?.surface == "人" -> {
                        readings += Triple("フタリ", "名詞", "一般"); i += 2; continue
                    }
                    token.surface == "今日" -> {
                        readings += Triple("キョウ", "名詞", "一般"); i++; continue
                    }
                    token.surface == "明日" -> {
                        readings += Triple("アシタ", "名詞", "一般"); i++; continue
                    }
                    token.surface == "昨日" -> {
                        readings += Triple("キノウ", "名詞", "一般"); i++; continue
                    }
                }

                val pos1    = token.partOfSpeechLevel1 ?: ""
                val pos2    = token.partOfSpeechLevel2 ?: ""
                val surface = token.surface ?: ""
                val reading = token.reading?.takeIf { it.isNotBlank() && it != "*" }

                val kata = when {
                    pos1 == "助詞" -> when (surface) {
                        "は" -> "ワ"
                        "へ" -> "エ"
                        "を" -> "オ"
                        else -> reading ?: surface
                    }
                    else -> reading ?: surface
                }
                readings += Triple(kata, pos1, pos2)
                i++
            }

            val kataBuf = StringBuilder()
            readings.forEachIndexed { idx, (kata, pos1, pos2) ->
                val prevKata = readings.getOrNull(idx - 1)?.first ?: ""
                val prevEndsWithSokuon = prevKata.endsWith("ッ") || prevKata.endsWith("っ")
                val noSpace = idx == 0
                    || prevEndsWithSokuon
                    || pos1 == "助動詞"
                    || pos2 == "接尾"
                    || pos1 == "記号"
                    || pos2 == "非自立"
                if (!noSpace) kataBuf.append(" ")
                kataBuf.append(kata)
            }

            val katakanaText = kataBuf.toString().replace("\\s+".toRegex(), " ").trim()

            val latin = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.icu.text.Transliterator
                    .getInstance("Katakana-Latin; Lower")
                    .transliterate(katakanaText)
            } else {
                katakanaText
            }

            latin
                .replace(Regex("n(?=[bp])"), "m")
                .replace(Regex("\\s+"), " ")
                .trim()

        } catch (e: Throwable) {
            Timber.e(e)
            null
        }
    }

    private val POLYPHONE_OVERRIDE = mapOf(
        '中' to "zhong",
        '行' to "xing",
        '长' to "chang",
        '重' to "zhong",
        '好' to "hao",
        '觉' to "jue",
        '得' to "de",
        '地' to "di",
        '的' to "de",
        '了' to "le",
        '还' to "hai",
        '只' to "zhi",
        '着' to "zhe",
        '没' to "mei",
        '为' to "wei",
        '难' to "nan",
        '空' to "kong",
        '间' to "jian",
        '数' to "shu",
        '差' to "cha",
        '调' to "diao",
        '传' to "chuan",
        '弹' to "tan",
        '发' to "fa",
        '分' to "fen",
        '过' to "guo",
        '和' to "he",
        '会' to "hui",
        '看' to "kan",
        '男' to "nan",
        '女' to "nu",
        '儿' to "er",
        '那' to "na",
        '哪' to "na",
        '啊' to "a",
        '吗' to "ma",
        '呢' to "ne",
        '吧' to "ba",
        '嗯' to "en",
        '哦' to "o",
        '喔' to "o",
        '哇' to "wa",
        '咦' to "yi",
        '呀' to "ya",
        '嘛' to "ma"
    )

    private val CONTEXT_PINYIN = mapOf(
        '音' to mapOf('乐' to "yue"),
        '快' to mapOf('乐' to "le"),
        '欢' to mapOf('乐' to "le"),
        '娱' to mapOf('乐' to "le"),
        '生' to mapOf('长' to "zhang"),
        '成' to mapOf('长' to "zhang"),
        '长' to mapOf('大' to "da"),
        '重' to mapOf('复' to "fu"),
        '再' to mapOf('重' to "chong"),
        '严' to mapOf('重' to "zhong"),
        '地' to mapOf('方' to "di"),
        '大' to mapOf('地' to "di"),
        '土' to mapOf('地' to "di")
    )

    fun romanizeChinese(text: String): String? {
        return try {
            val format = HanyuPinyinOutputFormat().apply {
                caseType = HanyuPinyinCaseType.LOWERCASE
                toneType = HanyuPinyinToneType.WITHOUT_TONE
            }

            val chars = text.toList()
            val sb = StringBuilder()
            var idx = 0

            while (idx < chars.size) {
                val c = chars[idx]
                val next = chars.getOrNull(idx + 1)

                when {
                    next == '儿' && idx + 1 < chars.size
                        && c.toString().matches(Regex("[\u4E00-\u9FA5]"))
                        && c != '儿' -> {
                        val base = getPinyin(c, format, prevChar = chars.getOrNull(idx - 1))
                        val erhua = base
                            .replace(Regex("ng$"), "r")
                            .replace(Regex("n$"), "r")
                            .let { if (!it.endsWith("r")) it + "r" else it }
                        sb.append(erhua).append(" ")
                        idx += 2
                        continue
                    }

                    c.toString().matches(Regex("[\u4E00-\u9FA5]")) -> {
                        sb.append(getPinyin(c, format, prevChar = chars.getOrNull(idx - 1))).append(" ")
                        idx++
                        continue
                    }

                    else -> {
                        sb.append(c)
                        idx++
                        continue
                    }
                }
            }

            sb.toString().replace(Regex("""\s+"""), " ").trim()
        } catch (e: Throwable) {
            Timber.e(e)
            null
        }
    }

    /**
     * Returns the preferred pinyin for [c], consulting in order:
     *  1. Context map (prevChar → thisChar → pinyin)
     *  2. Polyphone override table (dominant lyric-usage reading)
     *  3. Pinyin4j library (fallback)
     */
    private fun getPinyin(
        c: Char,
        format: HanyuPinyinOutputFormat,
        prevChar: Char? = null
    ): String {
        prevChar?.let { prev ->
            CONTEXT_PINYIN[prev]?.get(c)?.let { return it }
        }

        POLYPHONE_OVERRIDE[c]?.let { return it }

        return try {
            PinyinHelper.toHanyuPinyinStringArray(c, format)
                ?.firstOrNull()
                ?.trimEnd('0', '1', '2', '3', '4', '5')
                ?: c.toString()
        } catch (e: Exception) {
            c.toString()
        }
    }
}

private fun String.capitalizeFirstLetter(): String {
    if (this.isEmpty()) return this
    return this.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
}

object LyricsUtils {
    private val LRC_TIMESTAMP_TAG_REGEX = Regex("\\[\\d{1,2}:\\d{2}(?:[.:]\\d{1,3})?]")

    /**
     * Parses a String containing lyrics in LRC or plain-text format.
     * @param lyricsText The raw lyrics text to process.
     * @return A [Lyrics] object with either the 'plain' or 'synced' list populated.
     */
    fun parseLyrics(lyricsText: String?): Lyrics {
        if (lyricsText.isNullOrEmpty()) {
            return Lyrics(plain = emptyList(), synced = emptyList())
        }

        val entireLyricsHasKana = lyricsText.any { it in '\u3040'..'\u309F' || it in '\u30A0'..'\u30FF' }

        // Files written on macOS and iOS often store Vietnamese and other accented text
        // decomposed, with each tone mark as its own code point that a timed token can cut off.
        val normalizedInput = stripLeadingLyricsDocumentNoise(lyricsText).toNfc()
        if (looksLikeTtmlDocument(normalizedInput)) {
            val converted = TtmlLyricsParser.parseToEnhancedLrc(normalizedInput)
                ?: return Lyrics(plain = emptyList(), synced = emptyList())
            return parseLyrics(converted)
        }

        // Rust text engine is the sole parser (LRC/enhanced/Kugou/plain);
        // romanization of its result stays in Kotlin. Native failure or an
        // empty result yields empty lyrics rather than a Kotlin re-parse.
        val rustLyrics = CoreEngines.parseLyrics(normalizedInput)
        if (rustLyrics == null) {
            Timber.tag("LyricsUtils").w("Rust lyrics parser unavailable; returning empty lyrics")
            return Lyrics(plain = emptyList(), synced = emptyList())
        }
        val synced = rustLyrics.synced
        if (!synced.isNullOrEmpty()) {
            val paired = synced.map { line ->
                line.copy(
                    romanization = MultiLangRomanizer.romanizeLine(
                        line.line,
                        entireLyricsHasKana,
                    )
                )
            }
            val plainVersion = paired.map { line ->
                buildString {
                    append(line.line.ifBlank { line.background?.text.orEmpty() })
                    if (!line.romanization.isNullOrEmpty()) append("\n").append(line.romanization)
                    if (!line.translation.isNullOrEmpty()) append("\n").append(line.translation)
                }
            }
            return Lyrics(synced = paired, plain = plainVersion)
        }
        if (!rustLyrics.plain.isNullOrEmpty()) {
            return Lyrics(plain = rustLyrics.plain)
        }
        return Lyrics(plain = emptyList(), synced = emptyList())
    }

    internal fun stripLrcTimestamps(value: String): String {
        if (value.isEmpty()) return value
        val withoutTags = LRC_TIMESTAMP_TAG_REGEX.replace(value, "")
        return withoutTags.trimStart()
    }

    /**
     * Converts synced lyrics to LRC format string.
     * Each line is formatted as [mm:ss.xx]text, keeping `vN:` singer prefixes, `[bg: …]`
     * backing vocals and translations so the file reads back the same way.
     * @param syncedLines The list of synced lines to convert.
     * @return A string in LRC format.
     */
    fun syncedToLrcString(syncedLines: List<SyncedLine>): String =
        toEnhancedLrc(syncedLines, includeWordTimings = false)

    /**
     * Writes synced lyrics as enhanced LRC that [parseLyrics] reads back into the same lines:
     * a `vN:` singer prefix, `<mm:ss.xx>` syllable tags (plus a closing tag where a syllable's
     * end is known), a `[bg: …]` line for backing vocals, then translations at the line's time
     * (as `[tr: …]` lines under a line with no main text, see [translationLrcLine]).
     * The backing line comes before the translations so it attaches to the sung line again.
     */
    fun toEnhancedLrc(lines: List<SyncedLine>, includeWordTimings: Boolean = true): String {
        return lines.sortedBy { it.time }.flatMap { line ->
            val timestamp = "[${formatLrcTimestamp(line.time)}]"
            buildList {
                val body = line.words
                    ?.takeIf { includeWordTimings && it.isNotEmpty() }
                    ?.let(::formatTimedWords)
                    ?: line.line
                add(timestamp + line.voice?.let { "v$it:" }.orEmpty() + body)

                line.background?.let { background ->
                    val backgroundBody = background.words
                        ?.takeIf { includeWordTimings && it.isNotEmpty() }
                        ?.let(::formatTimedWords)
                        ?: background.text
                    if (backgroundBody.isNotBlank()) add("[bg:$backgroundBody]")
                }

                line.translation
                    ?.lines()
                    ?.filter { it.isNotBlank() }
                    ?.forEach { translationLine -> add(translationLrcLine(timestamp, line.line, translationLine)) }
            }
        }.joinToString("\n")
    }

    /**
     * One line of [mainLine]'s translation. A line with main text takes the next line at its own
     * time as its translation, which other players read too. An empty main line (sung only in the
     * background) cannot: a line sung at that time would read back as its translation, so its
     * translation is written as `[tr: …]` instead.
     */
    internal fun translationLrcLine(timestamp: String, mainLine: String, translationLine: String): String =
        if (mainLine.isBlank()) "[tr:$translationLine]" else timestamp + translationLine

    private fun formatTimedWords(words: List<SyncedWord>): String = buildString {
        words.forEachIndexed { index, word ->
            if (index > 0 && word.startsNewWord) append(' ')
            append('<').append(formatLrcTimestamp(word.time)).append('>').append(word.word)
            word.endTime
                ?.takeIf { it > word.time }
                ?.let { append('<').append(formatLrcTimestamp(it)).append('>') }
        }
    }

    internal fun formatLrcTimestamp(timeMs: Int): String {
        val safeTimeMs = timeMs.coerceAtLeast(0)
        val totalSeconds = safeTimeMs / 1_000
        val hundredths = (safeTimeMs % 1_000) / 10
        return String.format(Locale.US, "%02d:%02d.%02d", totalSeconds / 60, totalSeconds % 60, hundredths)
    }

    /**
     * Converts plain lyrics (list of lines) to a plain text string.
     * Strips any auto-generated romanization suffix (after '\n') before storage.
     * @param plainLines The list of plain text lines.
     * @return A string with each line separated by a newline.
     */
    fun plainToString(plainLines: List<String>): String {
        return plainLines.joinToString("\n") { it.substringBefore('\n') }
    }

    /**
     * Converts Lyrics object to LRC or plain text format based on available data.
     * Prefers synced lyrics if available.
     * @param lyrics The Lyrics object to convert.
     * @param preferSynced Whether to prefer synced lyrics over plain. Default true.
     * @return A string representation of the lyrics.
     */
    fun toLrcString(lyrics: Lyrics, preferSynced: Boolean = true): String {
        return if (preferSynced && !lyrics.synced.isNullOrEmpty()) {
            syncedToLrcString(lyrics.synced)
        } else if (!lyrics.plain.isNullOrEmpty()) {
            plainToString(lyrics.plain)
        } else if (!lyrics.synced.isNullOrEmpty()) {
            syncedToLrcString(lyrics.synced)
        } else {
            ""
        }
    }
}

private fun String.toNfc(): String =
    if (Normalizer.isNormalized(this, Normalizer.Form.NFC)) this else Normalizer.normalize(this, Normalizer.Form.NFC)

internal fun stripLeadingLyricsDocumentNoise(value: String): String {
    return value.trimStart { char ->
        char.isWhitespace() ||
            char == '\uFEFF' ||
            Character.getType(char).toByte() == Character.FORMAT
    }
}

internal fun looksLikeTtmlDocument(value: String): Boolean {
    // Match bare <tt>, namespaced <tt:tt>, and SMIL wrappers (<smil>) used
    // by some Apple Music and broadcast TTML variants.
    fun String.startsWithTtmlRoot(): Boolean =
        startsWith("<tt", ignoreCase = true) ||
            startsWith("<smil", ignoreCase = true)

    if (value.startsWithTtmlRoot()) return true

    if (!value.startsWith("<?xml", ignoreCase = true)) return false

    return value
        .substringAfter("?>", missingDelimiterValue = "")
        .trimStart()
        .startsWithTtmlRoot()
}

@Composable
fun ProviderText(
    providerText: String,
    uri: String,
    modifier: Modifier = Modifier,
    textAlign: TextAlign? = null,
    accentColor: Color? = null
) {
    val uriHandler = LocalUriHandler.current
    val linkColor = accentColor ?: MaterialTheme.colorScheme.primary
    val textColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    val annotatedString = buildAnnotatedString {
        withStyle(style = SpanStyle(color = textColor)) {
            append(providerText)
        }
        withLink(
            LinkAnnotation.Url(
                url = uri,
                styles = TextLinkStyles(style = SpanStyle(color = linkColor))
            )
        ) {
            append(" LRCLIB")
        }
    }

    val baseStyle = MaterialTheme.typography.bodySmall
    val finalStyle = textAlign?.let { baseStyle.copy(textAlign = it) } ?: baseStyle

    Text(
        text = annotatedString,
        style = finalStyle,
        modifier = modifier
    )
}

/**
 * A composable that displays a row of animated bubbles that morph into
 * musical notes as they rise and back into circles as they fall.
 *
 * @param positionFlow A flow emitting the current playback position in ms.
 * @param time The start time at which these bubbles become visible.
 * @param color The base colour for the bubbles and notes.
 * @param nextTime The end time at which these bubbles disappear.
 * @param modifier Modifier applied to this layout.
 */
@Composable
fun BubblesLine(
    positionFlow: Flow<Long>,
    time: Int,
    color: Color,
    nextTime: Int,
    modifier: Modifier = Modifier,
) {
    val position by positionFlow.collectAsStateWithLifecycle(initialValue = 0L)
    val isCurrent = position in time until nextTime
    val transition = rememberInfiniteTransition(label = "bubbles_transition")

    val animatedValue by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ), label = "bubble_animation_progress"
    )

    var show by remember { mutableStateOf(false) }
    LaunchedEffect(isCurrent) {
        show = isCurrent
    }

    if (show) {
        val density = LocalDensity.current
        val bubbleRadius = remember(density) { with(density) { 4.dp.toPx() } }

        val (morphableCircle, morphableNote) = remember(bubbleRadius) {
            val circleNodes = createCirclePathNodes(radius = bubbleRadius)
            val noteNodes = createVectorNotePathNodes(targetSize = bubbleRadius * 2.5f)

            makePathsCompatible(circleNodes, noteNodes)
            circleNodes to noteNodes
        }

        Canvas(modifier = modifier.size(64.dp, 48.dp)) {
            val bubbleCount = 3
            val bubbleColor = color.copy(alpha = 0.7f)

            for (i in 0 until bubbleCount) {
                val progress = (animatedValue + i * (1f / bubbleCount)) % 1f
                val yOffset = sin(progress * 2 * PI).toFloat() * 8.dp.toPx()

                val morphProgress = when {
                    progress in 0f..0.25f -> progress / 0.25f
                    progress in 0.25f..0.5f -> 1.0f - (progress - 0.25f) / 0.25f
                    else -> 0f
                }.coerceIn(0f, 1f)

                val scale = lerpFloat(1.0f, 1.4f, morphProgress)

                val xOffsetCorrection = lerpFloat(0f, bubbleRadius * 1.8f, morphProgress)

                val morphedPath = lerpPath(
                    start = morphableCircle,
                    stop = morphableNote,
                    fraction = morphProgress
                ).toPath()

                translate(left = (size.width / (bubbleCount + 1)) * (i + 1)) {
                    val drawOffset = Offset(x = xOffsetCorrection, y = size.height / 2 + yOffset)

                    translate(left = drawOffset.x, top = drawOffset.y) {
                        scale(scale = scale, pivot = Offset.Zero) {
                            drawPath(
                                path = morphedPath,
                                color = bubbleColor
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun lerpPath(start: List<PathNode>, stop: List<PathNode>, fraction: Float): List<PathNode> {
    return start.mapIndexed { index, startNode ->
        val stopNode = stop[index]
        when (startNode) {
            is PathNode.MoveTo -> {
                val stopMoveTo = stopNode as PathNode.MoveTo
                PathNode.MoveTo(
                    lerpFloat(startNode.x, stopMoveTo.x, fraction),
                    lerpFloat(startNode.y, stopMoveTo.y, fraction)
                )
            }
            is PathNode.CurveTo -> {
                val stopCurveTo = stopNode as PathNode.CurveTo
                PathNode.CurveTo(
                    lerpFloat(startNode.x1, stopCurveTo.x1, fraction),
                    lerpFloat(startNode.y1, stopCurveTo.y1, fraction),
                    lerpFloat(startNode.x2, stopCurveTo.x2, fraction),
                    lerpFloat(startNode.y2, stopCurveTo.y2, fraction),
                    lerpFloat(startNode.x3, stopCurveTo.x3, fraction),
                    lerpFloat(startNode.y3, stopCurveTo.y3, fraction)
                )
            }
            else -> startNode
        }
    }
}

private fun lerpFloat(start: Float, stop: Float, fraction: Float): Float {
    return start + (stop - start) * fraction
}

private fun List<PathNode>.toPath(): Path = Path().apply {
    this@toPath.forEach { node ->
        when (node) {
            is PathNode.MoveTo -> moveTo(node.x, node.y)
            is PathNode.LineTo -> lineTo(node.x, node.y)
            is PathNode.CurveTo -> cubicTo(node.x1, node.y1, node.x2, node.y2, node.x3, node.y3)
            is PathNode.Close -> close()
            else -> {}
        }
    }
}

private fun makePathsCompatible(nodes1: MutableList<PathNode>, nodes2: MutableList<PathNode>): Pair<MutableList<PathNode>, MutableList<PathNode>> {
    while (nodes1.size < nodes2.size) {
        nodes1.add(nodes1.size - 1, nodes1[nodes1.size - 2])
    }
    while (nodes2.size < nodes1.size) {
        nodes2.add(nodes2.size - 1, nodes2[nodes2.size - 2])
    }
    return nodes1 to nodes2
}

private fun createVectorNotePathNodes(targetSize: Float): MutableList<PathNode> {
    val pathData = "M239.5,1.9c-4.6,1.1 -8.7,3.6 -12.2,7.3 -6.7,6.9 -6.3,-2.5 -6.3,151.9 0,76.9 -0.3,140 -0.7,140.2 -0.5,0.3 -4.2,-0.9 -8.3,-2.5 -48.1,-19.3 -102.8,-8.3 -138.6,27.7 -35.8,36.1 -41.4,85.7 -13.6,120.7 18.6,23.4 52.8,37.4 86.2,35.3 34.8,-2.1 65.8,-16 89.5,-39.9 14.5,-14.6 24.9,-31.9 30.7,-50.6l2.3,-7.5 0.2,-133c0.2,-73.2 0.5,-133.6 0.8,-134.2 0.8,-2.4 62,28.5 84.3,42.4 22.4,14.1 34.1,30.4 37.2,51.9 2.4,16.5 -2.2,34.5 -13,50.9 -6,9.1 -7,12.1 -4.8,14.3 2.2,2.2 5.3,1.2 13.8,-4.5 26.4,-17.9 45.6,-48 50,-78.2 1.9,-12.9 0.8,-34.3 -2.4,-46.1 -8.7,-31.7 -30.4,-58 -64.1,-77.8 -64.3,-37.9 -116,-67.3 -119.6,-68.1 -5,-1.2 -7.1,-1.2 -11.4,-0.2z"
    val parser = PathParser().parsePathString(pathData)

    val groupScale = 0.253f
    val bounds = Path().apply { parser.toPath(this) }.getBounds()
    val maxDimension = max(bounds.width, bounds.height)
    val scale = if (maxDimension > 0f) targetSize / (maxDimension * groupScale) else 1f

    val matrix = Matrix()
    matrix.translate(x = -bounds.left, y = -bounds.top)
    matrix.scale(x = groupScale * scale, y = groupScale * scale)
    val finalWidth = bounds.width * groupScale * scale
    val finalHeight = bounds.height * groupScale * scale

    matrix.translate(x = -finalWidth / 2f, y = -finalHeight / 2f)

    return parser.toNodes().toAbsolute().transform(matrix).toCurvesOnly()
}

private fun createCirclePathNodes(radius: Float): MutableList<PathNode> {
    val kappa = 0.552284749831f
    val rk = radius * kappa
    return mutableListOf(
        PathNode.MoveTo(0f, -radius),
        PathNode.CurveTo(rk, -radius, radius, -rk, radius, 0f),
        PathNode.CurveTo(radius, rk, rk, radius, 0f, radius),
        PathNode.CurveTo(-rk, radius, -radius, rk, -radius, 0f),
        PathNode.CurveTo(-radius, -rk, -rk, -radius, 0f, -radius),
        PathNode.Close
    )
}

private fun List<PathNode>.toAbsolute(): MutableList<PathNode> {
    val absoluteNodes = mutableListOf<PathNode>()
    var currentX = 0f
    var currentY = 0f
    this.forEach { node ->
        when (node) {
            is PathNode.MoveTo -> { currentX = node.x; currentY = node.y; absoluteNodes.add(node) }
            is PathNode.RelativeMoveTo -> { currentX += node.dx; currentY += node.dy; absoluteNodes.add(PathNode.MoveTo(currentX, currentY)) }
            is PathNode.LineTo -> { currentX = node.x; currentY = node.y; absoluteNodes.add(node) }
            is PathNode.RelativeLineTo -> { currentX += node.dx; currentY += node.dy; absoluteNodes.add(PathNode.LineTo(currentX, currentY)) }
            is PathNode.CurveTo -> { currentX = node.x3; currentY = node.y3; absoluteNodes.add(node) }
            is PathNode.RelativeCurveTo -> {
                absoluteNodes.add(PathNode.CurveTo(currentX + node.dx1, currentY + node.dy1, currentX + node.dx2, currentY + node.dy2, currentX + node.dx3, currentY + node.dy3))
                currentX += node.dx3; currentY += node.dy3
            }
            is PathNode.Close -> absoluteNodes.add(node)
            else -> {}
        }
    }
    return absoluteNodes
}

private fun MutableList<PathNode>.toCurvesOnly(): MutableList<PathNode> {
    val curveNodes = mutableListOf<PathNode>()
    var lastX = 0f
    var lastY = 0f

    this.forEach { node ->
        when(node) {
            is PathNode.MoveTo -> { curveNodes.add(node); lastX = node.x; lastY = node.y }
            is PathNode.LineTo -> { curveNodes.add(PathNode.CurveTo(lastX, lastY, node.x, node.y, node.x, node.y)); lastX = node.x; lastY = node.y }
            is PathNode.CurveTo -> { curveNodes.add(node); lastX = node.x3; lastY = node.y3 }
            is PathNode.Close -> curveNodes.add(node)
            else -> {}
        }
    }
    return curveNodes
}

private fun List<PathNode>.transform(matrix: Matrix): MutableList<PathNode> {
    return this.map { node ->
        when (node) {
            is PathNode.MoveTo -> {
                val p = matrix.map(Offset(node.x, node.y))
                PathNode.MoveTo(p.x, p.y)
            }
            is PathNode.LineTo -> {
                val p = matrix.map(Offset(node.x, node.y))
                PathNode.LineTo(p.x, p.y)
            }
            is PathNode.CurveTo -> {
                val p1 = matrix.map(Offset(node.x1, node.y1))
                val p2 = matrix.map(Offset(node.x2, node.y2))
                val p3 = matrix.map(Offset(node.x3, node.y3))
                PathNode.CurveTo(p1.x, p1.y, p2.x, p2.y, p3.x, p3.y)
            }
            else -> node
        }
    }.toMutableList()
}
