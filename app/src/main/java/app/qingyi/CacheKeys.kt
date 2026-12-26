package app.qingyi

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/**
 * 严格无损规范化键（用于磁盘缓存、内存精确键与 single-flight）
 * + 会话内受限模糊匹配层（严禁回写磁盘缓存、严禁链式传递 A≈B, B≈C）。
 */
internal object CacheKeys {
    const val NORM_VERSION = 1
    const val CACHE_SCHEMA_VERSION = 1

    private val ZERO_WIDTH_RE = Regex("""[​‌‍﻿⁠­]""")
    private val SMART_SINGLE_QUOTE_RE = Regex("[\u2018\u2019\u201A]")
    private val SMART_DOUBLE_QUOTE_RE = Regex("[\u201C\u201D\u201E]")
    private val SMART_DASH_RE = Regex("[\u2012\u2013\u2014\u2212]")
    private val MULTI_SPACE_RE = Regex("""\s+""")
    private val COMBINING_MARKS_RE = Regex("""\p{Mn}+""")
    private val ISOLATED_LOWER_L_RE = Regex("""(?<![\p{L}\p{N}])l(?![\p{L}\p{N}])""")
    private val DIGITS_RE = Regex("""\d+""")
    private val CURRENCY_OR_SIGN_NUM_RE = Regex("""([$€£¥%+\-])\s*(\d+(?:[.,]\d+)?)|(\d+(?:[.,]\d+)?)\s*(%)""")
    private val LEADING_PUNCT_RE = Regex("""^\p{P}+""")
    private val TRAILING_PUNCT_RE = Regex("""\p{P}+$""")
    private val WORD_SPLIT_RE = Regex("""\s+""")
    private val TRAILING_ICON_V_RE = Regex("""(?:^|\s)[vV∨▾⌄]$""")

    private val NEGATION_AND_TOGGLE_WORDS = setOf(
        "no", "not", "never", "none", "without",
        "don't", "dont", "doesn't", "doesnt", "didn't", "didnt",
        "won't", "wont", "can't", "cant", "cannot", "isn't", "isnt", "aren't", "arent",
        "off", "on", "enable", "enabled", "disable", "disabled",
        "allow", "allowed", "deny", "denied", "block", "blocked", "unblock",
        "true", "false", "yes"
    )

    private val SINGLE_LETTER_PREFIX_WORDS = setOf(
        "option", "model", "plan", "step", "tier", "type", "version",
        "grade", "part", "level", "room", "gate", "section", "group",
        "class", "item", "choice", "variant", "mode", "stage", "phase", "rank"
    )

    /** 仅允许在短句 1 字符差里放行的视觉形近字符对（均按小写比较）。 */
    private val VISUAL_CONFUSABLE_PAIRS: Set<Pair<Char, Char>> = setOf(
        'i' to 'l', 'l' to 'i',
        'i' to '1', '1' to 'i',
        'l' to '1', '1' to 'l',
        'l' to '|', '|' to 'l',
        'i' to '|', '|' to 'i',
        'o' to '0', '0' to 'o'
    )

    data class TranslationContextSig(
        val engine: String,
        val model: String,
        val sourceLang: String = "en",
        val targetLang: String = "zh",
        val glossaryHash: String = "",
        val normVersion: Int = NORM_VERSION,
        val schemaVersion: Int = CACHE_SCHEMA_VERSION
    ) {
        val sig: String by lazy {
            sha256Hex("v$normVersion|s$schemaVersion|$engine|$model|$sourceLang->$targetLang|$glossaryHash")
        }
    }

    /**
     * 严格无损 normKey（供磁盘缓存与 single-flight 使用）：
     * 1. NFC 重组（不做 NFKC，不剥 \p{Mn}，不做 l->i）
     * 2. 去零宽字符与软连字符
     * 3. 智能引号/破折号归一
     * 4. 空白压缩与首尾修剪
     * 5. lowercase(Locale.ROOT)
     * 严格保留 \p{S}（$ € £ ¥ % + -）、孤立单字母/数字（Plan L、Option B/C、v2.3、5 v）及变音符。
     */
    fun losslessNormKey(raw: String): String {
        if (raw.isEmpty()) return ""
        var s = Normalizer.normalize(raw, Normalizer.Form.NFC)
        s = ZERO_WIDTH_RE.replace(s, "")
        s = SMART_SINGLE_QUOTE_RE.replace(s, "'")
        s = SMART_DOUBLE_QUOTE_RE.replace(s, "\"")
        s = SMART_DASH_RE.replace(s, "-")
        s = MULTI_SPACE_RE.replace(s, " ").trim()
        return s.lowercase(Locale.ROOT)
    }

    fun cacheKeyHash(normKey: String, contextSig: String): String =
        sha256Hex("$contextSig\u0000$normKey")

    fun sha256Hex(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    private fun isExtendedLatinIconNoise(c: Char): Boolean {
        val cp = c.code
        // 明确限定 Latin Ext-A/B (U+0100..U+024F) 与 Latin Ext Additional (U+1E00..U+1EFF)
        // 明确排除 Latin-1 (U+0080..U+00FF，保护法语 à / 德语 ü) 及 CJK
        return (cp in 0x0100..0x024F) || (cp in 0x1E00..0x1EFF)
    }

    private fun isPunctuationOnly(c: Char): Boolean {
        val t = Character.getType(c)
        return t == Character.CONNECTOR_PUNCTUATION.toInt() ||
            t == Character.DASH_PUNCTUATION.toInt() ||
            t == Character.START_PUNCTUATION.toInt() ||
            t == Character.END_PUNCTUATION.toInt() ||
            t == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
            t == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
            t == Character.OTHER_PUNCTUATION.toInt()
    }

    /**
     * 仅用于会话内 fuzzy 层的清洗指纹（严禁作为磁盘缓存键，严禁回写磁盘）。
     */
    fun fuzzyFingerprint(
        raw: String,
        sourceLang: String = "en",
        stripIconTrailingV: Boolean = false
    ): String {
        if (raw.isEmpty()) return ""
        // 1. NFC 重组
        var s = Normalizer.normalize(raw, Normalizer.Form.NFC)
        // 2. 去零宽字符与软连字符
        s = ZERO_WIDTH_RE.replace(s, "")
        // 3. 分词并清洗孤立/粘连图标杂符（仅 \p{P} 临时剥除，严禁剥 \p{S} 如 $ € % + -）
        val rawTokens = MULTI_SPACE_RE.split(s.trim()).filter { it.isNotEmpty() }
        val cleanedTokens = ArrayList<String>(rawTokens.size)
        for (tok in rawTokens) {
            val core = TRAILING_PUNCT_RE.replace(LEADING_PUNCT_RE.replace(tok, ""), "")
            if (core.length == 1 && isExtendedLatinIconNoise(core[0])) {
                // 如 "ķ"、"ộ:" -> 丢弃图标杂符 token
                continue
            }
            // 处理粘连在英文词首的孤立扩展拉丁图标杂符，如 "ķGood" -> "Good"
            // 不误伤词尾带变音符的词（如 "Haikų"，交由步骤 5 的 NFD + 剥 \p{Mn} 归一为 Haiku）
            val unglued = if (
                tok.length >= 3 &&
                isExtendedLatinIconNoise(tok[0]) &&
                tok[1] in 'A'..'Z' &&
                tok.substring(1).all { it.code < 128 }
            ) {
                tok.substring(1)
            } else {
                tok
            }
            cleanedTokens.add(unglued)
        }
        s = cleanedTokens.joinToString(" ")
        if (stripIconTrailingV) {
            s = TRAILING_ICON_V_RE.replace(s, "").trim()
        }
        // 4 & 5. 仅英文源语言开启孤立小写 l -> i 与 NFD 剥 \p{Mn}
        if (sourceLang.equals("en", ignoreCase = true)) {
            s = ISOLATED_LOWER_L_RE.replace(s, "i")
            s = Normalizer.normalize(s, Normalizer.Form.NFD)
            s = COMBINING_MARKS_RE.replace(s, "")
            s = Normalizer.normalize(s, Normalizer.Form.NFC)
        }
        // 6 & 7. 智能引号/破折号归一 + lowercase(Locale.ROOT) + 空白压缩
        s = SMART_SINGLE_QUOTE_RE.replace(s, "'")
        s = SMART_DOUBLE_QUOTE_RE.replace(s, "\"")
        s = SMART_DASH_RE.replace(s, "-")
        s = MULTI_SPACE_RE.replace(s, " ").trim()
        return s.lowercase(Locale.ROOT)
    }

    private fun extractCurrencyAndSignSignatures(raw: String): List<String> =
        CURRENCY_OR_SIGN_NUM_RE.findAll(raw).map { m ->
            val sign1 = m.groupValues[1]
            val num1 = m.groupValues[2]
            val num2 = m.groupValues[3]
            val sign2 = m.groupValues[4]
            if (sign1.isNotEmpty()) "$sign1$num1" else "$num2$sign2"
        }.toList()

    private fun extractDigitSequence(raw: String): List<String> =
        DIGITS_RE.findAll(raw).map { it.value }.toList()

    private fun extractNegationAndToggleMultiset(fp: String): Map<String, Int> {
        val counts = HashMap<String, Int>()
        for (tok in WORD_SPLIT_RE.split(fp)) {
            val w = TRAILING_PUNCT_RE.replace(LEADING_PUNCT_RE.replace(tok, ""), "")
            if (w in NEGATION_AND_TOGGLE_WORDS) {
                counts[w] = (counts[w] ?: 0) + 1
            }
        }
        return counts
    }

    internal fun diceBigramSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.length < 2 || b.length < 2) return 0.0
        val ga = HashMap<String, Int>()
        for (i in 0 until a.length - 1) {
            val bg = a.substring(i, i + 2)
            ga[bg] = (ga[bg] ?: 0) + 1
        }
        val gb = HashMap<String, Int>()
        for (i in 0 until b.length - 1) {
            val bg = b.substring(i, i + 2)
            gb[bg] = (gb[bg] ?: 0) + 1
        }
        var inter = 0
        for ((k, va) in ga) {
            val vb = gb[k] ?: continue
            inter += minOf(va, vb)
        }
        val total = (a.length - 1) + (b.length - 1)
        return if (total <= 0) 0.0 else (2.0 * inter) / total
    }

    /** 检查两个字符串是否仅有 <= 1 处差异且该差异落在视觉形近字符对或纯标点内。 */
    private fun isSingleConfusableOrPunctDiff(a: String, b: String): Boolean {
        if (a == b) return true
        if (abs(a.length - b.length) > 1) return false
        if (a.length == b.length) {
            var diffIdx = -1
            for (i in a.indices) {
                if (a[i] != b[i]) {
                    if (diffIdx >= 0) return false
                    diffIdx = i
                }
            }
            if (diffIdx < 0) return true
            val ca = a[diffIdx]
            val cb = b[diffIdx]
            if (isPunctuationOnly(ca) && isPunctuationOnly(cb)) return true
            return (ca to cb) in VISUAL_CONFUSABLE_PAIRS
        }
        // 长度差 1：只允许增删纯标点（不允许增删任意字母或数字）
        val longer = if (a.length > b.length) a else b
        val shorter = if (a.length > b.length) b else a
        var i = 0
        var j = 0
        var skipped: Char? = null
        while (i < longer.length && j < shorter.length) {
            if (longer[i] == shorter[j]) {
                i++; j++
            } else if (skipped == null) {
                skipped = longer[i]; i++
            } else {
                return false
            }
        }
        if (skipped == null && i < longer.length) skipped = longer[i]
        return skipped != null && isPunctuationOnly(skipped)
    }

    private fun wordTokens(fp: String): List<String> =
        WORD_SPLIT_RE.split(fp).map { TRAILING_PUNCT_RE.replace(LEADING_PUNCT_RE.replace(it, ""), "") }.filter { it.isNotEmpty() }

    /**
     * 判断两个词序列是否满足“整词增删硬拦截 + 防止整词替换”护栏：
     * - 增删任何长度 >= 2 的词一律拒绝（拦截 Deep Research Max Preview <-> Deep Research Preview、Fiverr <-> Notifications）；
     * - 仅在总词数 >= 3 且非数字、非选项/型号单字母标签（Option B/C, Model X/Y, Plan L）时豁免夹杂的孤立单字符 ASCII 噪声；
     * - 对齐位置上不同的两个词，短词(<=3)必须为形近字差异，长词必须编辑距离小且非全词替换。
     */
    private fun passesWordGuards(toksA: List<String>, toksB: List<String>): Boolean {
        if (toksA.isEmpty() || toksB.isEmpty()) return false
        if (toksA == toksB) return true
        if (abs(toksA.size - toksB.size) > 1) return false

        if (toksA.size != toksB.size) {
            val longer = if (toksA.size > toksB.size) toksA else toksB
            val shorter = if (toksA.size > toksB.size) toksB else toksA
            if (longer.size < 3) return false
            var i = 0
            var j = 0
            var extraIdx = -1
            while (i < longer.lengthOrSize() && j < shorter.size) {
                if (longer[i] == shorter[j] || isWordOcrClose(longer[i], shorter[j])) {
                    i++; j++
                } else if (extraIdx < 0) {
                    extraIdx = i; i++
                } else {
                    return false
                }
            }
            if (extraIdx < 0 && i < longer.size) extraIdx = i
            if (extraIdx < 0) return false
            val extra = longer[extraIdx]
            // 严禁豁免长度 >= 2 的整词、数字、或跟在 option/model/plan 等词后的单字母标签
            if (extra.length != 1) return false
            if (extra[0].isDigit()) return false
            if (extraIdx > 0 && longer[extraIdx - 1] in SINGLE_LETTER_PREFIX_WORDS) return false
            return true
        }

        // 同词数：逐词比对，严禁整词替换与短词非形近替换
        var diffWords = 0
        for (i in toksA.indices) {
            val wa = toksA[i]
            val wb = toksB[i]
            if (wa == wb) continue
            diffWords++
            if (diffWords > 2) return false
            // 若前一个词是 option/model/plan 等，单字母不同直接拒绝（防 Option B <-> Option C）
            if (i > 0 && toksA[i - 1] in SINGLE_LETTER_PREFIX_WORDS && wa.length <= 2 && wb.length <= 2) {
                return false
            }
            if (!isWordOcrClose(wa, wb)) return false
        }
        return true
    }

    private fun List<String>.lengthOrSize(): Int = this.size

    private fun isWordOcrClose(a: String, b: String): Boolean {
        if (a == b) return true
        val maxLen = maxOf(a.length, b.length)
        val minLen = minOf(a.length, b.length)
        if (minLen <= 3) {
            // 短词（如 No/Go, on/in, AIs/Als, B/C）严格限制为 1 字符形近/标点差
            return isSingleConfusableOrPunctDiff(a, b)
        }
        val dist = levenshteinDist(a, b, maxAllowed = 2)
        if (dist > 2) return false
        // 4~5 字词（如 Haiku/Halku）最多 1 字差；>=6 字词最多 2 字差且 <= 35%
        if (maxLen <= 5) return dist <= 1
        return dist.toFloat() / maxLen <= 0.35f
    }

    /**
     * 会话内受限模糊匹配判定（不含区域门控；调用方必须叠加空间重叠/同窗校验）。
     */
    fun isSafeFuzzyMatch(
        candidateRaw: String,
        existingRaw: String,
        sourceLang: String = "en",
        candidateStrippedIconV: Boolean = false,
        existingStrippedIconV: Boolean = false
    ): Boolean {
        // 1. 数字序列强一致（5 vs 8, 5.5 vs 3.5 直接拒绝）
        if (extractDigitSequence(candidateRaw) != extractDigitSequence(existingRaw)) return false
        // 2. 货币/正负号/百分号强一致（$50 vs €50 vs 50, +1 vs -1 直接拒绝）
        if (extractCurrencyAndSignSignatures(candidateRaw) != extractCurrencyAndSignSignatures(existingRaw)) return false

        val fpA = fuzzyFingerprint(candidateRaw, sourceLang, candidateStrippedIconV)
        val fpB = fuzzyFingerprint(existingRaw, sourceLang, existingStrippedIconV)
        if (fpA.isEmpty() || fpB.isEmpty()) return false

        // 3. 否定词与开关状态词强一致
        if (extractNegationAndToggleMultiset(fpA) != extractNegationAndToggleMultiset(fpB)) return false

        if (fpA == fpB) return true

        // 4. 整词增删与整词替换硬拦截
        val toksA = wordTokens(fpA)
        val toksB = wordTokens(fpB)
        if (!passesWordGuards(toksA, toksB)) return false

        // 5. 长度分级阈值
        val minLen = minOf(fpA.length, fpB.length)
        val maxLen = maxOf(fpA.length, fpB.length)
        if (minLen < 12) {
            return isSingleConfusableOrPunctDiff(fpA, fpB)
        }
        val maxLenDiff = maxOf(3, (maxLen * 0.15f).toInt())
        if (abs(fpA.length - fpB.length) > maxLenDiff) return false
        val dice = diceBigramSimilarity(fpA, fpB)
        return dice >= 0.85
    }
}

/**
 * 会话内受限模糊索引（仅存原始已译条目，绝不插入 fuzzy 别名，杜绝 A≈B, B≈C 链式传递；
 * 每次查询必须叠加同窗同会话与空间区域门控，且严禁回写磁盘缓存）。
 */
internal class SessionFuzzyIndex {
    data class Entry(
        val blockId: Long,
        val normKey: String,
        val rawText: String,
        val box: LineBox,
        val windowEpoch: Long,
        val sessionId: Long,
        val textVersion: Int
    )

    private val entries = LinkedHashMap<Long, Entry>()

    @Synchronized
    fun putOriginal(entry: Entry) {
        if (entries.size > 512) {
            val firstKey = entries.keys.firstOrNull()
            if (firstKey != null) entries.remove(firstKey)
        }
        entries[entry.blockId] = entry
    }

    @Synchronized
    fun removeBlock(blockId: Long) {
        entries.remove(blockId)
    }

    @Synchronized
    fun clearWindow(windowEpoch: Long) {
        entries.entries.removeAll { it.value.windowEpoch != windowEpoch }
    }

    @Synchronized
    fun clearAll() {
        entries.clear()
    }

    /**
     * 在当前会话与窗口内，仅对空间重叠/邻近的原始已译条目执行受限 fuzzy 匹配。
     * 返回命中的原始 normKey（绝不修改或链式写入索引）。
     */
    @Synchronized
    fun findMatch(
        candidateRaw: String,
        candidateBox: LineBox,
        windowEpoch: Long,
        sessionId: Long,
        sourceLang: String = "en",
        hasTranslation: (String) -> Boolean
    ): Entry? {
        for (e in entries.values) {
            if (e.sessionId != sessionId || e.windowEpoch != windowEpoch) continue
            if (!hasTranslation(e.normKey)) continue
            if (!passesRegionGate(candidateBox, e.box)) continue
            if (CacheKeys.isSafeFuzzyMatch(candidateRaw, e.rawText, sourceLang)) {
                return e
            }
        }
        return null
    }

    companion object {
        internal fun passesRegionGate(a: LineBox, b: LineBox): Boolean {
            val interL = maxOf(a.left, b.left)
            val interT = maxOf(a.top, b.top)
            val interR = minOf(a.right, b.right)
            val interB = minOf(a.bottom, b.bottom)
            if (interR > interL && interB > interT) {
                val interArea = (interR - interL).toLong() * (interB - interT).toLong()
                val minArea = minOf(
                    maxOf(1L, a.width.toLong() * a.height.toLong()),
                    maxOf(1L, b.width.toLong() * b.height.toLong())
                )
                if (interArea.toFloat() / minArea.toFloat() >= 0.35f) return true
            }
            // 允许微小垂直/水平抖动（同列、中心距小于 1.2 倍行高）
            val refH = maxOf(a.height, b.height, 1)
            val dy = abs(((a.top + a.bottom) - (b.top + b.bottom)) / 2)
            val dx = abs(a.left - b.left)
            return dy <= (refH * 1.2f).toInt() && dx <= (refH * 2.0f).toInt()
        }
    }
}
