package app.qingyi

import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow

/**
 * 0.14.104 数字源译一致性检查。
 * 原则：正确舍入放行（按译文显示精度），货币/百分号/正负号/年份不许丢不许编，
 * 中文数字与阿拉伯数字同等校验，重复借用同一个译文数字不算数。
 */
internal object NumberSafety {
    // 单字母量级单位只认紧贴数字的写法（5K/2M）；带空格的 8859 B、AS2 B 是普通字母，不当量级。
    private val EN_NUM_RE = Regex(
        """(?i)(?<!\d)(USD|EUR|GBP|JPY|CNY|RMB|[$€£¥])?\s*([+\-−])?\s*(\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?)(?:\s*(%|thousand|million|billion|trillion)|([kmb])(?![a-z]))?"""
    )
    private val ZH_NUM_RE = Regex(
        """(负|正)?\s*([$€£¥+\-−])?\s*(\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?)\s*(%|万亿|十亿|百万|千万|十万|兆|亿|万|千)?\s*(美元|欧元|英镑|日元|人民币|元(?![旦素首凶年件月]))?"""
    )
    private val RAW_NUM_RE = Regex("""[+\-−]?\d{1,3}(?:,\d{3})+(?:\.\d+)?|[+\-−]?\d+(?:\.\d+)?""")
    private val ZH_WORD_NUM_RE = Regex("""[零一二两三四五六七八九十百千万亿兆点]+""")

    data class NumericToken(
        val raw: String,
        val baseValue: Double,
        val scaledValue: Double,
        val isPercent: Boolean,
        val hasDecimal: Boolean,
        val hasScale: Boolean,
        val sign: Int = 1,
        val currency: String? = null,
        val decimals: Int = 0,
        val scaleMult: Double = 1.0,
        val isYear: Boolean = false,
        val start: Int = -1,
        val end: Int = -1
    ) {
        /** 译文显示精度步长：11亿 -> 1亿，11.3亿 -> 0.1亿，19.99 -> 0.01 */
        val displayStep: Double get() = scaleMult * 10.0.pow(-decimals)
    }

    data class ConsistencyResult(val ok: Boolean, val reason: String = "ok")

    fun extractRawNumberTokens(text: String): List<String> =
        RAW_NUM_RE.findAll(text).map { it.value.replace(",", "").replace("−", "-") }.toList()

    fun hasNumberConflict(oldSrc: String, newSrc: String): Boolean {
        val a = extractRawNumberTokens(oldSrc)
        val b = extractRawNumberTokens(newSrc)
        if (a.isEmpty() && b.isEmpty()) return false
        return a != b
    }

    private fun enCurrency(raw: String?): String? = when (raw?.uppercase(Locale.ROOT)) {
        "$", "USD" -> "USD"
        "€", "EUR" -> "EUR"
        "£", "GBP" -> "GBP"
        "¥" -> "YEN_AMBIG"
        "JPY" -> "JPY"
        "CNY", "RMB" -> "CNY"
        else -> null
    }

    private fun enWordCurrency(src: String): Set<String> {
        val s = src.lowercase(Locale.ROOT)
        val out = HashSet<String>()
        if (Regex("""\bdollars?\b""").containsMatchIn(s)) out.add("USD")
        if (Regex("""\beuros?\b""").containsMatchIn(s)) out.add("EUR")
        if (Regex("""\bpounds?\s+sterling\b""").containsMatchIn(s)) out.add("GBP") // pounds alone is usually weight (磅), not GBP
        if (Regex("""\byen\b""").containsMatchIn(s)) out.add("JPY")
        if (Regex("""\byuan\b|\brmb\b""").containsMatchIn(s)) out.add("CNY")
        return out
    }

    private fun zhCurrency(word: String?, symbol: String?): String? = when (word) {
        "美元" -> "USD"
        "欧元" -> "EUR"
        "英镑" -> "GBP"
        "日元" -> "JPY"
        "人民币" -> "CNY"
        "元" -> "YUAN_AMBIG"
        else -> enCurrency(symbol)
    }

    internal fun extractEnglishNumbers(src: String): List<NumericToken> {
        val out = ArrayList<NumericToken>()
        for (m in EN_NUM_RE.findAll(src.replace('％', '%'))) {
            val numStr = m.groupValues[3].replace(",", "")
            val base = numStr.toDoubleOrNull() ?: continue
            val unit = m.groupValues[4].lowercase(Locale.ROOT).trim()
                .ifEmpty { m.groupValues[5].lowercase(Locale.ROOT).trim() }
            val (mult, isPct, hasScale) = when (unit) {
                "%" -> Triple(1.0, true, false)
                "thousand", "k" -> Triple(1e3, false, true)
                "million", "m" -> Triple(1e6, false, true)
                "billion", "b" -> Triple(1e9, false, true)
                "trillion" -> Triple(1e12, false, true)
                else -> Triple(1.0, false, false)
            }
            val sign = if (m.groupValues[2] == "-" || m.groupValues[2] == "−") -1 else 1
            val decimals = numStr.substringAfter('.', "").length
            out.add(
                NumericToken(
                    raw = m.value.trim(),
                    baseValue = base,
                    scaledValue = sign * base * mult,
                    isPercent = isPct,
                    hasDecimal = decimals > 0,
                    hasScale = hasScale,
                    sign = sign,
                    currency = enCurrency(m.groupValues[1].ifEmpty { null }),
                    decimals = decimals,
                    scaleMult = mult,
                    isYear = !hasScale && !isPct && decimals == 0 && base in 1900.0..2099.0 &&
                        m.groupValues[1].isEmpty(),
                    start = m.range.first, end = m.range.last + 1
                )
            )
        }
        applyRangePercent(out, src)
        return out
    }

    /** 中文数字词转数值：五万=50000，十一亿=1.1e9，一点五=1.5。解析不了返回 null。 */
    internal fun parseChineseWordNumber(s: String): Double? {
        if (s.isEmpty()) return null
        val digit = mapOf('零' to 0.0, '一' to 1.0, '二' to 2.0, '两' to 2.0, '三' to 3.0,
            '四' to 4.0, '五' to 5.0, '六' to 6.0, '七' to 7.0, '八' to 8.0, '九' to 9.0)
        val smallUnit = mapOf('十' to 10.0, '百' to 100.0, '千' to 1000.0)
        val bigUnit = mapOf('万' to 1e4, '亿' to 1e8, '兆' to 1e12)
        val parts = s.split("点", limit = 2)
        fun parseIntPart(t: String): Double? {
            if (t.isEmpty()) return 0.0
            var total = 0.0
            var section = 0.0
            var pending: Double? = null
            var sawAny = false
            var lastBigUnit = 0.0
            var pendingAfterBig = false
            var zeroAfterBig = false
            var lastSmallUnit = 0.0
            var zeroAfterSmall = false
            for (c in t) {
                when {
                    digit.containsKey(c) -> {
                        if (c == '零' && lastBigUnit > 0.0 && pending == null) zeroAfterBig = true
                        if (c == '零' && lastSmallUnit > 0.0 && pending == null) zeroAfterSmall = true
                        pending = digit[c]; sawAny = true
                        pendingAfterBig = lastBigUnit > 0.0 && section == 0.0
                    }
                    smallUnit.containsKey(c) -> {
                        section += (pending ?: 1.0) * smallUnit[c]!!
                        pending = null; sawAny = true; pendingAfterBig = false
                        lastSmallUnit = smallUnit[c]!!; zeroAfterSmall = false
                    }
                    bigUnit.containsKey(c) -> {
                        section += pending ?: 0.0
                        if (section == 0.0) section = 1.0
                        total += section * bigUnit[c]!!
                        section = 0.0; pending = null; sawAny = true
                        lastBigUnit = bigUnit[c]!!; pendingAfterBig = false; zeroAfterBig = false
                        lastSmallUnit = 0.0; zeroAfterSmall = false
                    }
                    else -> return null
                }
            }
            if (!sawAny) return null
            // 一万五=15000 / 一千五=1500 / 一百五=150 (trailing digit takes next place),
            // but 一万零五=10005 / 一千零五=1005 (explicit zero keeps ones place)
            val tail = when {
                pending == null -> 0.0
                pendingAfterBig && !zeroAfterBig && section == 0.0 -> pending!! * (lastBigUnit / 10.0)
                lastSmallUnit > 0.0 && !zeroAfterSmall -> pending!! * (lastSmallUnit / 10.0)
                else -> pending!!
            }
            return total + section + tail
        }
        val intPart = parseIntPart(parts[0]) ?: return null
        if (parts.size == 1) return intPart
        val frac = parts[1]
        if (frac.isEmpty() || frac.any { !digit.containsKey(it) }) return null
        var f = 0.0
        var place = 0.1
        for (c in frac) { f += digit[c]!! * place; place /= 10.0 }
        return intPart + f
    }

    internal fun extractChineseNumbers(dst: String): List<NumericToken> {
        val out = ArrayList<NumericToken>()
        val arabicRanges = ArrayList<IntRange>()
        // 百分之五十 / 百分之50 = 50%
        for (m in Regex("""百分之\s*(\d+(?:\.\d+)?|[零一二两三四五六七八九十百千万亿兆点]+)""").findAll(dst)) {
            val rawNum = m.groupValues[1]
            val v = rawNum.toDoubleOrNull() ?: parseChineseWordNumber(rawNum) ?: continue
            arabicRanges.add(m.range)
            val dec = when {
                rawNum.contains('.') -> rawNum.substringAfter('.', "").length
                rawNum.contains('点') -> rawNum.substringAfter('点', "").length
                else -> 0
            }
            out.add(NumericToken(raw = m.value, baseValue = v, scaledValue = v, isPercent = true,
                hasDecimal = dec > 0, hasScale = false, decimals = dec,
                start = m.range.first, end = m.range.last + 1))
        }
        for (m in ZH_NUM_RE.findAll(dst.replace('％', '%'))) {
            if (arabicRanges.any { m.range.first in it }) continue // already counted as 百分之X
            val numStr = m.groupValues[3].replace(",", "")
            val base = numStr.toDoubleOrNull() ?: continue
            arabicRanges.add(m.range)
            val unit = m.groupValues[4].trim()
            val (mult, isPct, hasScale) = when (unit) {
                "%" -> Triple(1.0, true, false)
                "千" -> Triple(1e3, false, true)
                "万" -> Triple(1e4, false, true)
                "十万" -> Triple(1e5, false, true)
                "百万" -> Triple(1e6, false, true)
                "千万" -> Triple(1e7, false, true)
                "亿" -> Triple(1e8, false, true)
                "十亿" -> Triple(1e9, false, true)
                "万亿", "兆" -> Triple(1e12, false, true)
                else -> Triple(1.0, false, false)
            }
            val sign = if (m.groupValues[1] == "负" || m.groupValues[2] == "-" || m.groupValues[2] == "−") -1 else 1
            val decimals = numStr.substringAfter('.', "").length
            out.add(
                NumericToken(
                    raw = m.value.trim(),
                    baseValue = base,
                    scaledValue = sign * base * mult,
                    isPercent = isPct,
                    hasDecimal = decimals > 0,
                    hasScale = hasScale,
                    sign = sign,
                    currency = zhCurrency(m.groupValues[5].ifEmpty { null }, m.groupValues[2].ifEmpty { null }),
                    decimals = decimals,
                    scaleMult = mult,
                    isYear = !hasScale && !isPct && decimals == 0 && base in 1900.0..2099.0,
                    start = m.range.first, end = m.range.last + 1
                )
            )
        }
        // 中文数字词（五万/十一亿）：只认带量级或多字组合，单个一/十等口语量词不算关键数字，避免误伤。
        for (m in ZH_WORD_NUM_RE.findAll(dst)) {
            if (arabicRanges.any { m.range.first in it || m.range.last in it }) continue
            val w = m.value
            // Idioms are not quantities: 万一 / 千万不要 / 千万别 / 万万不可
            val tailAfter = dst.substring(m.range.last + 1).take(3)
            val isIdiom = w == "万一" || w == "万万" ||
                (w == "千万" && (tailAfter.startsWith("不要") || tailAfter.startsWith("别"))) ||
                (w == "万万" && tailAfter.startsWith("不"))
            if (isIdiom) continue
            val hasBigScale = w.any { it in "万亿兆" }
            if (!hasBigScale && w.length < 3) continue
            val v = parseChineseWordNumber(w) ?: continue
            val sign = if (m.range.first > 0 && dst[m.range.first - 1] == '负') -1 else 1
            // 货币词紧跟其后时一并认
            val tail = dst.substring(m.range.last + 1).take(3)
            val curWord = listOf("美元", "欧元", "英镑", "日元", "人民币").firstOrNull { tail.startsWith(it) }
                ?: if (tail.startsWith("元") && !tail.startsWith("元年") && !tail.startsWith("元件") &&
                    !tail.startsWith("元旦") && !tail.startsWith("元素") && !tail.startsWith("元月")) "元" else null
            out.add(
                NumericToken(
                    raw = w,
                    baseValue = v,
                    scaledValue = sign * v,
                    isPercent = tail.startsWith("%") || tail.startsWith("％"),
                    hasDecimal = w.contains('点'),
                    hasScale = hasBigScale,
                    sign = sign,
                    currency = zhCurrency(curWord, null),
                    decimals = if (w.contains('点')) w.substringAfter('点', "").length else 0,
                    // Display step = last unit place: 十一亿 -> 1亿, 五万 -> 1万 (correct-rounding precision)
                    scaleMult = when {
                        w.contains('点') -> 1.0
                        Regex("千[一二两三四五六七八九]$").containsMatchIn(w) -> 1e2
                        Regex("百[一二两三四五六七八九]$").containsMatchIn(w) -> 1e1
                        Regex("万[一二两三四五六七八九]$").containsMatchIn(w) -> 1e3
                        w.endsWith('兆') -> 1e12
                        w.endsWith('亿') -> 1e8
                        w.endsWith('万') -> 1e4
                        w.endsWith('千') -> 1e3
                        w.endsWith('百') -> 1e2
                        w.endsWith('十') -> 1e1
                        else -> 1.0
                    },
                    start = m.range.first, end = m.range.last + 1
                )
            )
        }
        out.sortBy { it.start }
        applyRangePercent(out, dst)
        return out
    }

    /** Range percent by position: 10-20% / 10到20% / 10%-20% — both ends percent.
     *  Uses token positions, so repeated values elsewhere are not mis-marked. */
    private fun applyRangePercent(out: MutableList<NumericToken>, src: String) {
        for (i in 0 until out.size - 1) {
            val a = out[i]; val b = out[i + 1]
            if (a.start < 0 || b.start < a.end) continue
            val between = src.substring(a.end, b.start)
            if (!Regex("""^\s*[-–—~到至]\s*$""").matches(between)) continue
            if (!a.isPercent && b.isPercent) out[i] = a.copy(isPercent = true)
            if (a.isPercent && !b.isPercent) out[i + 1] = b.copy(isPercent = true)
        }
    }

    private fun currencyCompatible(en: String?, zh: String?): Boolean {
        if (en == null || zh == null) return true // 段级检查负责丢/编货币
        if (en == zh) return true
        // ¥ 本身分不清日元/人民币：译文保留 ¥ 才算对，擅自定成日元或人民币都不放行
        if (en == "YEN_AMBIG") return zh == "YEN_AMBIG"
        // 「元」只对人民币成立，不对美元/日元
        if (zh == "YUAN_AMBIG") return en == "CNY"
        return false
    }

    /** 正确舍入：zh 显示值必须是 en 真值按 zh 显示精度四舍五入（半入）的结果。 */
    private fun isCorrectRounding(en: NumericToken, zh: NumericToken): Boolean {
        val step = zh.displayStep
        if (step <= 0.0) return false
        val rounded = floor(abs(en.scaledValue) / step + 0.5) * step
        return abs(rounded - abs(zh.scaledValue)) <= step * 1e-6 + 1e-9
    }

    private fun valuesMatch(en: NumericToken, zh: NumericToken): Boolean {
        if (en.sign != zh.sign) return false
        if (en.isPercent != zh.isPercent) return false // 丢 % 或编 % 都拒
        if (!currencyCompatible(en.currency, zh.currency)) return false
        if (en.isYear || zh.isYear) {
            return en.scaledValue == zh.scaledValue && !zh.hasScale
        }
        // 货币金额不许舍入：$19.99 -> 20美元 拒；$19.99 -> 19.99美元 过
        val currencyInvolved = en.currency != null || zh.currency != null
        if (currencyInvolved) {
            if (abs(en.scaledValue - zh.scaledValue) <= 0.005 + 1e-9) return true
            // Large amounts with scale may round to display precision: $1.13 billion -> 11亿美元.
            // Small money stays exact: $19.99 -> 20美元 rejected.
            if ((en.hasScale || zh.hasScale) && abs(en.scaledValue) >= 1e6) return isCorrectRounding(en, zh)
            return false
        }
        // 量级换算允许按译文精度正确舍入：1.13 billion -> 11亿 过，1.16 -> 11亿 拒，1.05 -> 11亿 过
        if (en.hasScale || zh.hasScale) {
            if (abs(en.scaledValue - zh.scaledValue) <= 1e-6) return true
            return isCorrectRounding(en, zh)
        }
        // 百分比小数允许正确舍入到译文精度：33.3% -> 33% 过
        if (en.isPercent && en.hasDecimal) return isCorrectRounding(en, zh)
        // 普通计数/小数精确对齐：1,000.50 -> 1000.50 过，-> 1001 拒
        return abs(en.scaledValue - zh.scaledValue) <= 0.005 + 1e-9
    }

    private fun isCritical(t: NumericToken): Boolean =
        t.hasScale || t.hasDecimal || t.isPercent || t.isYear || t.currency != null || abs(t.scaledValue) >= 100.0

    fun checkTranslationConsistency(srcEn: String, dstZh: String): ConsistencyResult {
        val enNums = extractEnglishNumbers(srcEn)
        val zhNums = extractChineseNumbers(dstZh)
        val enCurrencies = enNums.mapNotNull { it.currency }.toSet() + enWordCurrency(srcEn)
        val zhCurrencies = zhNums.mapNotNull { it.currency }.toSet() +
            listOf("美元" to "USD", "欧元" to "EUR", "英镑" to "GBP", "日元" to "JPY", "人民币" to "CNY")
                .filter { dstZh.contains(it.first) }.map { it.second }.toSet()

        // 货币段级检查：编货币、丢货币、货币对不上都拒
        if (zhCurrencies.isNotEmpty() && enCurrencies.isEmpty()) {
            return ConsistencyResult(false, "currency_hallucination:${zhCurrencies.joinToString(",")}")
        }
        if (enCurrencies.isNotEmpty() && zhCurrencies.isEmpty()) {
            return ConsistencyResult(false, "currency_missing:${enCurrencies.joinToString(",")}")
        }
        for (zc in zhCurrencies) {
            if (enCurrencies.none { currencyCompatible(it, zc) }) {
                return ConsistencyResult(false, "currency_mismatch:en=${enCurrencies.joinToString(",")} zh=$zc")
            }
        }

        // Retained tokens are not quantities only in non-quantity contexts:
        // 4K画质 / 3M胶带 / 5B模型 kept as-is. 5K用户 is a quantity (no bypass),
        // and 15B does not contain a retained 5B (exact token boundary required).
        val nonQtyZh = listOf("画质", "胶带", "模型", "分辨率", "视频", "屏幕", "显示器", "摄像头", "传感器", "芯片", "画幅", "像素", "镜头", "电视", "投影")
        val qtyEn = listOf("users", "user", "people", "customers", "downloads", "subscribers", "followers", "views", "dollars", "yuan", "items", "units", "sales", "revenue", "population", "videos", "photos", "files", "messages", "comments", "likes", "shares", "orders", "products", "apps")
        // Repeated retained tokens match by count: two en 5B need two zh 5B to both bypass.
        val zhFlat = dstZh.replace(" ", "")
        // Per-occurrence context: each repeated token judged by ITS following word,
        // each zh occurrence by its own tail. "5B model and 5B users" -> only first retained.
        val retainedBudget = HashMap<String, Int>()
        val eligibleIdx = HashSet<Int>()
        enNums.forEachIndexed { idx, t ->
            if (!t.raw.any { it.isLetter() }) return@forEachIndexed
            val enTail = (if (t.end in 0..srcEn.length) srcEn.substring(t.end)
                          else srcEn.substringAfter(t.raw, "")).trimStart().lowercase(Locale.ROOT)
            if (qtyEn.any { enTail.startsWith(it) }) return@forEachIndexed
            eligibleIdx.add(idx)
            if (!retainedBudget.containsKey(t.raw)) {
                val occ = Regex("(?i)(?<![0-9A-Za-z])" + Regex.escape(t.raw.replace(" ", "")) + "(?![0-9A-Za-z])")
                    .findAll(zhFlat).filter { m ->
                        val zhTail = zhFlat.substring(m.range.last + 1).take(10)
                        nonQtyZh.any { zhTail.startsWith(it) || zhTail.contains(it) }
                    }.count()
                if (occ > 0) retainedBudget[t.raw] = occ
            }
        }
        val retainedRaw = retainedBudget.keys.toSet()
        val critical = enNums.filterIndexed { idx, t ->
            if (!isCritical(t)) return@filterIndexed false
            if (idx !in eligibleIdx) return@filterIndexed true // quantity occurrence never bypasses
            val budget = retainedBudget[t.raw] ?: 0
            if (budget > 0) { retainedBudget[t.raw] = budget - 1; false } else true
        }
        if (critical.isEmpty() && zhNums.none { isCritical(it) }) return ConsistencyResult(true)
        if (zhNums.isEmpty()) {
            return if (critical.isEmpty()) ConsistencyResult(true)
            else ConsistencyResult(false, "missing_numeric_in_zh:${critical.first().raw}")
        }

        // 单射匹配：每个关键英文数字占一个不同的译文数字，重复借用不算数
        // 增广路匹配：重复值缺项时避免穷举排列，仍允许舍入候选重新分配。
        val owner = IntArray(zhNums.size) { -1 }
        fun assign(idx: Int, visited: BooleanArray): Boolean {
            for (j in zhNums.indices) {
                if (visited[j] || !valuesMatch(critical[idx], zhNums[j])) continue
                visited[j] = true
                if (owner[j] == -1 || assign(owner[j], visited)) {
                    owner[j] = idx
                    return true
                }
            }
            return false
        }
        if (critical.size > zhNums.size || critical.indices.any { !assign(it, BooleanArray(zhNums.size)) }) {
            val firstBad = critical.firstOrNull { e -> zhNums.none { z -> valuesMatch(e, z) } } ?: critical.first()
            return ConsistencyResult(
                false,
                "numeric_mismatch:${firstBad.raw} zhNums=[${zhNums.joinToString(",") { it.raw }}]"
            )
        }
        // 译文凭空多出的关键数字也要查（能对上任一英文数字的除外）
        for (z in zhNums) {
            if (!isCritical(z)) continue
            if (enNums.none { e -> valuesMatch(e, z) } &&
                retainedRaw.none { it.equals(z.raw, ignoreCase = true) }) {
                return ConsistencyResult(false, "extra_numeric_in_zh:${z.raw}")
            }
        }
        return ConsistencyResult(true)
    }
}

/**
 * 极保守的首字母残留剥离（同 103）。
 */
internal object LeadingResidueGuard {
    private val FIRST_EN_WORD_RE = Regex("""^\s*([A-Za-z]+)""")
    private val STANDALONE_SINGLE_LETTER_RE = Regex("""(?i)(?:^|\s)[A-Za-z](?:\s|$|[-/])""")

    fun stripConservative(srcEn: String, dstZh: String): String {
        val zh = dstZh.trim()
        if (zh.length < 3) return dstZh
        val c0 = zh[0]
        val c1 = zh[1]
        if (c0 !in 'A'..'Z' && c0 !in 'a'..'z') return dstZh
        if (c1 !in '\u4e00'..'\u9fff') return dstZh
        val rest = zh.substring(1)
        if (rest.length < 2) return dstZh
        val m = FIRST_EN_WORD_RE.find(srcEn) ?: return dstZh
        val firstWord = m.groupValues[1]
        if (firstWord.length < 3) return dstZh
        if (firstWord.all { it in 'A'..'Z' }) return dstZh
        if (firstWord[0].lowercaseChar() != c0.lowercaseChar()) return dstZh
        if (STANDALONE_SINGLE_LETTER_RE.containsMatchIn(srcEn)) return dstZh
        return rest
    }
}

/**
 * 重复句清理：英文对半重复（103）+ 中文紧邻重复片段/重复子句（104）。
 * 在数字校验之前调用，校验对象就是最终上屏文本。
 */
internal object DuplicateSentenceGuard {
    fun dedupConsecutive(text: String): String {
        var trimmed = text.trim()
        if (trimmed.length < 16) return trimmed
        // 英文对半重复
        val words = trimmed.split(Regex("""\s+"""))
        if (words.size >= 6 && words.size % 2 == 0) {
            val half = words.size / 2
            val firstHalf = words.subList(0, half).joinToString(" ")
            val secondHalf = words.subList(half, words.size).joinToString(" ")
            if (CacheKeys.losslessNormKey(firstHalf) == CacheKeys.losslessNormKey(secondHalf)) {
                return firstHalf
            }
        }
        // 中文：重复子句（以 ，、； 切分，后句与前文大段重合则去掉后句）
        trimmed = dedupChineseClauses(trimmed)
        // 中文：紧邻重复片段 >=8 字（中间可隔标点）
        trimmed = dedupAdjacentRepeat(trimmed)
        return trimmed
    }

    private fun dedupChineseClauses(text: String): String {
        if (text.count { it in '\u4e00'..'\u9fff' } < 16) return text
        val parts = ArrayList<String>()
        var lastIdx = 0
        for (m in Regex("""[，、；,;]""").findAll(text)) {
            parts.add(text.substring(lastIdx, m.range.first))
            parts.add(m.value)
            lastIdx = m.range.last + 1
        }
        parts.add(text.substring(lastIdx))
        if (parts.size < 3) return text
        // parts 为 [子句, 分隔符, 子句, 分隔符, ...]
        val keep = ArrayList<String>()
        val seenText = StringBuilder()
        var i = 0
        var changed = false
        while (i < parts.size) {
            val clause = parts[i]
            val sep = if (i + 1 < parts.size) parts[i + 1] else ""
            val core = clause.trim()
                .removePrefix("而且").removePrefix("并且").removePrefix("同时").removePrefix("也")
                .trim()
            val isDup = core.length >= 8 && seenText.isNotEmpty() && run {
                // 后句开头 >=8 字在前文出现过，且后句大半能被前文覆盖
                val head = core.take(8)
                seenText.contains(head) && longestCommonSubstring(core, seenText.toString()) >= maxOf(8, core.length - 6)
            }
            if (isDup) {
                changed = true
                // 连同它前面的分隔符一起去掉：keep 末尾若是分隔符则移除
                if (keep.isNotEmpty() && keep.last().length == 1 && keep.last() in "，、；,;") {
                    keep.removeAt(keep.lastIndex)
                }
            } else {
                keep.add(clause)
                if (sep.isNotEmpty()) keep.add(sep)
                seenText.append(clause)
            }
            i += 2
        }
        if (!changed) return text
        return keep.joinToString("").trim().trimEnd('，', '、', '；', ',', ';')
    }

    private fun longestCommonSubstring(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        var best = 0
        val prev = IntArray(b.length + 1)
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                curr[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else 0
                if (curr[j] > best) best = curr[j]
            }
            System.arraycopy(curr, 0, prev, 0, curr.size)
            curr.fill(0)
        }
        return best
    }

    private fun dedupAdjacentRepeat(text: String): String {
        var s = text
        var guard = 0
        while (guard++ < 4) {
            var found: IntRange? = null
            // 找最长的紧邻重复：s[a..b) == s[b..c)，长度 >=8
            outer@ for (len in minOf(60, s.length / 2) downTo 8) {
                for (start in 0..s.length - 2 * len) {
                    val first = s.substring(start, start + len)
                    if (first.count { it in '\u4e00'..'\u9fff' } < 6) continue
                    if (s.substring(start + len, start + 2 * len) == first) {
                        found = (start + len) until (start + 2 * len)
                        break@outer
                    }
                }
            }
            val r = found ?: break
            s = s.removeRange(r)
        }
        return s
    }
}

/**
 * 按句切分（104）：整段 >120 字时在 Translator 内部切句逐句译，Item 粒度不变。
 * 不切小数（1.13）、缩写（Mr./e.g.）、首字母缩写（U.S.）。
 */
internal object SentenceSplitter {
    const val MAX_SENTENCE_CHARS = 120
    private val ABBREV = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "e.g", "i.e",
        "u.s", "u.k", "u.n", "approx", "fig", "no", "vol", "pp", "jan", "feb", "mar",
        "apr", "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec"
    )

    fun split(text: String, maxChars: Int = MAX_SENTENCE_CHARS): List<String> {
        val t = text.trim()
        if (t.isEmpty()) return listOf(t)
        // Always split into sentences (per-sentence queue/tries), cap each at maxChars.
        val sentences = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < t.length) {
            val c = t[i]
            if (c == '.' || c == '!' || c == '?' || c == ';') {
                val next = if (i + 1 < t.length) t[i + 1] else ' '
                val isBoundary = when {
                    c == '.' && i > 0 && t[i - 1].isDigit() && next.isDigit() -> false // 小数
                    c == '.' && isAbbrev(t, start, i) -> false
                    next == ' ' || next == '"' || next == '”' || next == ')' || i == t.length - 1 -> true
                    else -> false
                }
                if (isBoundary) {
                    val end = (i + 1).coerceAtMost(t.length)
                    val seg = t.substring(start, end).trim()
                    if (seg.isNotEmpty()) sentences.add(seg)
                    start = end
                    while (start < t.length && t[start] == ' ') start++
                    i = start
                    continue
                }
            }
            i++
        }
        if (start < t.length) {
            val seg = t.substring(start).trim()
            if (seg.isNotEmpty()) sentences.add(seg)
        }
        // 超长单句再按从句/空格切到 <=maxChars
        val out = ArrayList<String>()
        for (s in sentences) {
            var rest = s
            while (rest.length > maxChars) {
                val cut = findClauseCut(rest, maxChars)
                out.add(rest.substring(0, cut).trim())
                rest = rest.substring(cut).trim()
            }
            if (rest.isNotEmpty()) out.add(rest)
        }
        return out.ifEmpty { listOf(t) }
    }

    private fun isAbbrev(t: String, segStart: Int, dotIdx: Int): Boolean {
        var j = dotIdx - 1
        while (j >= segStart && (t[j].isLetter() || t[j] == '.')) j--
        val word = t.substring(j + 1, dotIdx).lowercase(Locale.ROOT)
        if (word in ABBREV) return true
        if (word.length == 1) return true // 首字母 J.
        return false
    }

    private fun findClauseCut(s: String, maxChars: Int): Int {
        val window = s.substring(0, maxChars)
        val clauseIdx = maxOf(window.lastIndexOf(", "), window.lastIndexOf("; "), window.lastIndexOf(": "))
        if (clauseIdx >= maxChars / 3) return clauseIdx + 1
        val spaceIdx = window.lastIndexOf(' ')
        if (spaceIdx >= maxChars / 3) return spaceIdx
        return maxChars
    }
}
