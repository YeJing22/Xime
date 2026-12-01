package com.kingzcheung.xime.correction

import android.content.Context
import com.kingzcheung.xime.rime.RimeEngine
import com.kingzcheung.xime.util.FileLogger
import java.io.File
import java.text.Normalizer
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.min
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 个人九键错题本纯逻辑容器（无 Android/JNI 依赖，可直接单测）。
 *
 * 规则：
 *  - 捕获「放弃/退格/进入拼音编辑」时的原始数字串 X（3..12 位纯 2-9 数字）；
 *  - 若在 [RETYPE_WINDOW_MS] 内成功上屏词 W（对应正确九键串 Y），且 X != Y、
 *    Damerau-Levenshtein(X, Y) <= [MAX_TYPO_DISTANCE]：
 *      · 普通退格/重输记 +1（累计 >= [ACTIVATE_THRESHOLD]=2 次正式激活）；
 *      · 拼音串编辑修正记 +2（意图明确，1 次直接激活）。
 *  - 防打架自动遗忘：当用户输入已激活的错码 X 时，若未选纠错词而选了原串词，
 *    `ignored` 递增；连续 [IGNORE_DECAY_STEPS]=3 次不选则 `count` 减 1（低于 2 自动休眠，归零淘汰）。
 */
internal class T9PersonalTypoBook(
    private val maxEntries: Int = 256,
) {
    companion object {
        const val ACTIVATE_THRESHOLD = 2
        const val MAX_TYPO_DISTANCE = 2
        const val RETYPE_WINDOW_MS = 10_000L
        const val IGNORE_DECAY_STEPS = 3

        fun isPureT9Digits(s: String): Boolean =
            s.isNotEmpty() && s.all { it in '2'..'9' }

        /** 将带声调或分隔符的拼音串归一化并映射为九键数字串（ü/v → '8'）。 */
        fun pinyinToT9Digits(pinyin: String): String {
            if (pinyin.isBlank()) return ""
            val nfd = Normalizer.normalize(pinyin.lowercase().replace('ü', 'v'), Normalizer.Form.NFD)
            val sb = StringBuilder(nfd.length)
            for (ch in nfd) {
                val d = when (ch) {
                    'a', 'b', 'c' -> '2'
                    'd', 'e', 'f' -> '3'
                    'g', 'h', 'i' -> '4'
                    'j', 'k', 'l' -> '5'
                    'm', 'n', 'o' -> '6'
                    'p', 'q', 'r', 's' -> '7'
                    't', 'u', 'v' -> '8'
                    'w', 'x', 'y', 'z' -> '9'
                    else -> null
                }
                if (d != null) sb.append(d)
            }
            return sb.toString()
        }

        /** Damerau-Levenshtein 编辑距离（替换、插入、删除、相邻交换均为 1）。 */
        fun damerauLevenshtein(a: String, b: String): Int {
            val n = a.length
            val m = b.length
            if (n == 0) return m
            if (m == 0) return n
            val dp = Array(n + 1) { IntArray(m + 1) }
            for (i in 0..n) dp[i][0] = i
            for (j in 0..m) dp[0][j] = j
            for (i in 1..n) {
                for (j in 1..m) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    var best = min(min(dp[i - 1][j] + 1, dp[i][j - 1] + 1), dp[i - 1][j - 1] + cost)
                    if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                        best = min(best, dp[i - 2][j - 2] + 1)
                    }
                    dp[i][j] = best
                }
            }
            return dp[n][m]
        }
    }

    data class Record(
        val wrongDigits: String,
        val rightDigits: String,
        val text: String,
        val pinyin: String,
        var count: Int,
        var ignored: Int = 0,
        var updatedAt: Long = 0L,
    ) {
        val active: Boolean get() = count >= ACTIVATE_THRESHOLD
    }

    data class Stats(
        val activeCount: Int,
        val pendingCount: Int,
    )

    private val records = LinkedHashMap<String, Record>() // key = "$wrongDigits|$text"
    private var pendingWrongDigits: String? = null
    private var pendingAtMs: Long = 0L
    private var pendingFromCodeEdit: Boolean = false

    fun loadRecords(list: List<Record>) {
        records.clear()
        for (r in list) {
            if (r.wrongDigits.length in 3..12 && r.text.isNotEmpty() && r.count > 0) {
                records["${r.wrongDigits}|${r.text}"] = r
            }
        }
    }

    fun allRecords(): List<Record> = records.values.toList()

    fun remove(wrongDigits: String, text: String): Boolean {
        return records.remove("$wrongDigits|$text") != null
    }

    fun clear() {
        records.clear()
        clearPending()
    }

    fun clearPending() {
        pendingWrongDigits = null
        pendingAtMs = 0L
        pendingFromCodeEdit = false
    }

    fun stats(): Stats {
        var active = 0
        var pending = 0
        for (r in records.values) {
            if (r.active) active++ else pending++
        }
        return Stats(active, pending)
    }

    /** 标记一次「重输」清空。 */
    fun onAbandon(digits: String, nowMs: Long) {
        if (!isPureT9Digits(digits) || digits.length !in 3..12) return
        pendingWrongDigits = digits
        pendingAtMs = nowMs
        pendingFromCodeEdit = false
    }

    /** 标记退格前的数字串：连续退格时保留最早（最长）的错码快照，避免被逐位回删冲掉。 */
    fun onBackspaceFrom(digits: String, nowMs: Long) {
        if (!isPureT9Digits(digits) || digits.length !in 3..12) return
        val cur = pendingWrongDigits
        val freshWindow = nowMs - pendingAtMs <= RETYPE_WINDOW_MS
        if (cur == null || !freshWindow || digits.length >= cur.length) {
            pendingWrongDigits = digits
            pendingAtMs = nowMs
            pendingFromCodeEdit = false
        }
    }

    /** 标记进入「九键拼音串编辑」前的原始数字串（意图明确，上屏时直接激活）。 */
    fun onEnterCodeEdit(digits: String, nowMs: Long) {
        if (!isPureT9Digits(digits) || digits.length !in 3..12) return
        pendingWrongDigits = digits
        pendingAtMs = nowMs
        pendingFromCodeEdit = true
    }

    /**
     * 处理一次完整上屏；返回 true 表示错题本状态发生了变更（需同步 C++ 与持久化）。
     */
    fun onFullCommit(
        committedInput: String,
        committedText: String,
        committedPinyin: String,
        wasCorrectionCandidate: Boolean,
        nowMs: Long,
    ): Boolean {
        var changed = false

        // 1) 正向衰减/巩固：如果本次输入本身命中了已有激活错题
        if (isPureT9Digits(committedInput)) {
            val matching = records.values.filter { it.wrongDigits == committedInput }.toList()
            for (r in matching) {
                if (wasCorrectionCandidate && r.text == committedText) {
                    if (r.ignored != 0) {
                        r.ignored = 0
                        r.updatedAt = nowMs
                        changed = true
                    }
                } else if (!wasCorrectionCandidate && r.active) {
                    r.ignored += 1
                    r.updatedAt = nowMs
                    if (r.ignored >= IGNORE_DECAY_STEPS) {
                        r.ignored = 0
                        r.count -= 1
                        if (r.count <= 0) {
                            records.remove("${r.wrongDigits}|${r.text}")
                        }
                    }
                    changed = true
                }
            }
        }

        // 2) 自学习闭合：检查是否存在窗口内的放弃/退格/编辑错码 X
        val wrong = pendingWrongDigits
        val fromEdit = pendingFromCodeEdit
        val withinWindow = wrong != null && (nowMs - pendingAtMs) in 0..RETYPE_WINDOW_MS
        clearPending()

        if (withinWindow && wrong != null && committedText.isNotBlank() && committedPinyin.isNotBlank()) {
            val rightDigits = pinyinToT9Digits(committedPinyin)
            if (rightDigits.length in 2..12 && rightDigits != wrong) {
                val dist = damerauLevenshtein(wrong, rightDigits)
                if (dist in 1..MAX_TYPO_DISTANCE) {
                    val key = "$wrong|$committedText"
                    val delta = if (fromEdit) ACTIVATE_THRESHOLD else 1
                    val existing = records[key]
                    if (existing != null) {
                        existing.count = (existing.count + delta).coerceAtMost(20)
                        existing.ignored = 0
                        existing.updatedAt = nowMs
                    } else {
                        trimIfNeeded()
                        records[key] = Record(
                            wrongDigits = wrong,
                            rightDigits = rightDigits,
                            text = committedText,
                            pinyin = committedPinyin.trim(),
                            count = delta,
                            ignored = 0,
                            updatedAt = nowMs,
                        )
                    }
                    changed = true
                }
            }
        }
        return changed
    }

    /** 序列化所有已达激活门槛的条目供 C++ 内存表加载（每行：wrong\ttext\tpinyin\tcount）。 */
    fun serializeActiveForNative(): String {
        val sb = StringBuilder()
        for (r in records.values) {
            if (!r.active) continue
            val cleanText = r.text.replace('\t', ' ').replace('\n', ' ')
            val cleanPinyin = r.pinyin.replace('\t', ' ').replace('\n', ' ')
            sb.append(r.wrongDigits)
                .append('\t').append(cleanText)
                .append('\t').append(cleanPinyin)
                .append('\t').append(r.count)
                .append('\n')
        }
        return sb.toString()
    }

    private fun trimIfNeeded() {
        if (records.size < maxEntries) return
        val victim = records.entries.minWithOrNull(
            compareBy<Map.Entry<String, Record>> { it.value.active }
                .thenBy { it.value.count }
                .thenBy { it.value.updatedAt }
        )?.key
        if (victim != null) records.remove(victim)
    }
}

/**
 * 九键（T9）双轨智能纠错协调器（独立于 26 键 [CorrectionPriors]）：
 *  - 轨道 1：8 个字母数字键（'2'..'9'）个人点击偏移去偏与 MAD 散度自校准；
 *  - 轨道 2：个人改错自学习错题本持久化与 C++ 侧实时同步。
 */
object T9CorrectionPriors {
    private const val TAG = "T9CorrectionPriors"
    private const val OFFSET_STATE_FILE = "corrector/t9_personal_offset.json"
    private const val TYPO_BOOK_FILE = "corrector/t9_personal_typos.json"
    private const val KEY_COUNT = 8          // '2'..'9'
    private const val RING_CAP = 256
    private const val ESTIMATE_EVERY = 96
    private const val MIN_N_PER_KEY = 24
    private const val MIN_N_GLOBAL = 160
    private const val MIN_N_SCALE = 240
    private const val OFF_GATE = 0.55f
    private const val SCALE_MIN = 0.14f
    private const val SCALE_MAX = 0.42f
    private const val PERSIST_MIN_MS = 60_000L

    private var appContext: Context? = null
    private var stateLoaded = false

    private val ringX = Array(KEY_COUNT) { ArrayDeque<Float>(RING_CAP) }
    private val ringY = Array(KEY_COUNT) { ArrayDeque<Float>(RING_CAP) }
    private var ringTotal = 0
    private var sinceEstimate = 0
    private var lastPersistAt = 0L

    private val actX = FloatArray(KEY_COUNT) { Float.NaN }
    private val actY = FloatArray(KEY_COUNT) { Float.NaN }
    private var globalX = Float.NaN
    private var globalY = Float.NaN
    private var scaleX = Float.NaN
    private var scaleY = Float.NaN

    private val typoBook = T9PersonalTypoBook()

    @Volatile
    var enabled: Boolean = false
        set(value) {
            field = value
            synchronized(this) {
                if (value && !stateLoaded) {
                    loadOffsetState()
                    loadTypoBook()
                    stateLoaded = true
                }
                syncNativeState()
            }
            FileLogger.i(TAG, "t9 correction enabled=$value")
        }

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    @Synchronized
    fun syncNativeState() {
        val engine = RimeEngine.getInstance()
        engine.t9SetCorrectionEnabled(enabled)
        if (enabled) {
            if (scaleX.isFinite() && scaleY.isFinite()) {
                engine.t9SetCorrectionChannelParams(scaleX, scaleY)
            }
            engine.t9SyncPersonalTypos(typoBook.serializeActiveForNative())
        }
    }

    data class PersonalTypoSnapshot(
        val wrongDigits: String,
        val rightDigits: String,
        val text: String,
        val pinyin: String,
        val count: Int,
        val ignored: Int,
        val active: Boolean,
    )

    @Synchronized
    fun personalTypoStats(): Pair<Int, Int> {
        if (!stateLoaded) {
            loadTypoBook()
        }
        val s = typoBook.stats()
        return s.activeCount to s.pendingCount
    }

    @Synchronized
    fun getPersonalTypoSnapshots(): List<PersonalTypoSnapshot> {
        if (!stateLoaded) {
            loadTypoBook()
        }
        return typoBook.allRecords()
            .sortedWith(
                compareByDescending<T9PersonalTypoBook.Record> { it.active }
                    .thenByDescending { it.count }
                    .thenByDescending { it.updatedAt }
            )
            .map {
                PersonalTypoSnapshot(
                    wrongDigits = it.wrongDigits,
                    rightDigits = it.rightDigits,
                    text = it.text,
                    pinyin = it.pinyin,
                    count = it.count,
                    ignored = it.ignored,
                    active = it.active,
                )
            }
    }

    @Synchronized
    fun removePersonalTypo(wrongDigits: String, text: String) {
        if (!stateLoaded) {
            loadTypoBook()
        }
        if (typoBook.remove(wrongDigits, text)) {
            appContext?.let { persistTypoBook(it) }
            RimeEngine.getInstance().t9SyncPersonalTypos(typoBook.serializeActiveForNative())
            FileLogger.i(TAG, "removed personal typo: $wrongDigits -> $text")
        }
    }

    @Synchronized
    fun clearPersonalTypos() {
        typoBook.clear()
        appContext?.let { persistTypoBook(it) }
        RimeEngine.getInstance().t9SyncPersonalTypos("")
        FileLogger.i(TAG, "personal typo book cleared")
    }

    @Synchronized
    fun onAbandonDigits(digits: String) {
        if (!enabled) return
        typoBook.onAbandon(digits, System.currentTimeMillis())
    }

    @Synchronized
    fun onBackspaceFrom(digits: String) {
        if (!enabled) return
        typoBook.onBackspaceFrom(digits, System.currentTimeMillis())
    }

    @Synchronized
    fun onEnterCodeEdit(digits: String) {
        if (!enabled) return
        typoBook.onEnterCodeEdit(digits, System.currentTimeMillis())
    }

    @Synchronized
    fun onT9FullCommit(
        committedInput: String,
        committedText: String,
        committedPinyin: String,
        wasCorrectionCandidate: Boolean,
    ) {
        if (!enabled) return
        val changed = typoBook.onFullCommit(
            committedInput = committedInput,
            committedText = committedText,
            committedPinyin = committedPinyin,
            wasCorrectionCandidate = wasCorrectionCandidate,
            nowMs = System.currentTimeMillis(),
        )
        if (changed) {
            RimeEngine.getInstance().t9SyncPersonalTypos(typoBook.serializeActiveForNative())
            appContext?.let { persistTypoBook(it) }
            val s = typoBook.stats()
            FileLogger.i(TAG, "typo book updated: active=${s.activeCount} pending=${s.pendingCount}")
        }
    }

    @Synchronized
    fun observeAndCalibrate(
        digit: Char,
        rawOffX: Float?,
        rawOffY: Float?,
    ): Pair<Float, Float> {
        if (!enabled) return Float.NaN to Float.NaN
        val idx = digit - '2'
        if (idx !in 0 until KEY_COUNT) return Float.NaN to Float.NaN
        val ox = rawOffX ?: return Float.NaN to Float.NaN
        val oy = rawOffY ?: return Float.NaN to Float.NaN
        if (!ox.isFinite() || !oy.isFinite()) return Float.NaN to Float.NaN

        observe(idx, ox, oy)
        val calX = if (actX[idx].isFinite()) ox - actX[idx] else ox
        val calY = if (actY[idx].isFinite()) oy - actY[idx] else oy
        return calX to calY
    }

    private fun observe(idx: Int, ox: Float, oy: Float) {
        if (abs(ox) > OFF_GATE || abs(oy) > OFF_GATE) return
        val rx = ringX[idx]
        val ry = ringY[idx]
        rx.addLast(ox)
        ry.addLast(oy)
        if (rx.size > RING_CAP) {
            rx.removeFirst()
            ry.removeFirst()
        }
        ringTotal++
        if (++sinceEstimate >= ESTIMATE_EVERY) {
            sinceEstimate = 0
            reestimate()
        }
    }

    private fun reestimate() {
        val g = pooledMedians()
        globalX = g.first
        globalY = g.second
        for (i in 0 until KEY_COUNT) {
            if (ringX[i].size >= MIN_N_PER_KEY) {
                actX[i] = medianOf(FloatArray(ringX[i].size) { ringX[i].elementAt(it) })
                actY[i] = medianOf(FloatArray(ringY[i].size) { ringY[i].elementAt(it) })
            } else if (globalX.isFinite()) {
                actX[i] = globalX
                actY[i] = globalY
            }
        }
        estimateScale()
        if (scaleX.isFinite() && scaleY.isFinite()) {
            RimeEngine.getInstance().t9SetCorrectionChannelParams(scaleX, scaleY)
        }
        appContext?.let { persistOffsetState(it) }
    }

    private fun loadOffsetState() {
        val ctx = appContext ?: return
        try {
            val f = File(ctx.filesDir, OFFSET_STATE_FILE)
            if (!f.exists()) return
            val obj = Json.parseToJsonElement(f.readText()).jsonObject
            val g = obj["global"]?.jsonArray
            val gx = g?.getOrNull(0)?.jsonPrimitive?.floatOrNull ?: Float.NaN
            val gy = g?.getOrNull(1)?.jsonPrimitive?.floatOrNull ?: Float.NaN
            globalX = gx
            globalY = gy
            (obj["keys"] as? JsonObject)?.forEach { (k, v) ->
                val idx = (k.firstOrNull() ?: ' ') - '2'
                if (idx in 0 until KEY_COUNT && v is JsonArray && v.size >= 2) {
                    actX[idx] = v[0].jsonPrimitive.floatOrNull ?: Float.NaN
                    actY[idx] = v[1].jsonPrimitive.floatOrNull ?: Float.NaN
                }
            }
            for (i in 0 until KEY_COUNT) {
                if (actX[i].isNaN() && gx.isFinite()) {
                    actX[i] = gx
                    actY[i] = gy
                }
            }
            (obj["sigma"] as? JsonArray)?.let { a ->
                if (a.size >= 2) {
                    val sx = a[0].jsonPrimitive.floatOrNull ?: Float.NaN
                    val sy = a[1].jsonPrimitive.floatOrNull ?: Float.NaN
                    if (sx in SCALE_MIN..SCALE_MAX && sy in SCALE_MIN..SCALE_MAX) {
                        scaleX = sx
                        scaleY = sy
                    }
                }
            }
        } catch (e: Throwable) {
            FileLogger.i(TAG, "load t9 offset state failed: ${e.message}")
        }
    }

    private fun persistOffsetState(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastPersistAt < PERSIST_MIN_MS) return
        lastPersistAt = now
        try {
            val f = File(ctx.filesDir, OFFSET_STATE_FILE)
            f.parentFile?.mkdirs()
            val keys = buildJsonObject {
                for (i in 0 until KEY_COUNT) {
                    if (actX[i].isFinite() && ringX[i].size >= MIN_N_PER_KEY) {
                        put(('2' + i).toString(), buildJsonArray {
                            add(JsonPrimitive(round4(actX[i])))
                            add(JsonPrimitive(round4(actY[i])))
                        })
                    }
                }
            }
            f.writeText(buildJsonObject {
                put("n_taps", ringTotal)
                if (globalX.isFinite() && globalY.isFinite()) {
                    put("global", buildJsonArray {
                        add(JsonPrimitive(round4(globalX)))
                        add(JsonPrimitive(round4(globalY)))
                    })
                }
                put("keys", keys)
                if (scaleX.isFinite() && scaleY.isFinite()) {
                    put("sigma", buildJsonArray {
                        add(JsonPrimitive(round4(scaleX)))
                        add(JsonPrimitive(round4(scaleY)))
                    })
                }
            }.toString())
        } catch (e: Throwable) {
            FileLogger.i(TAG, "persist t9 offset state failed: ${e.message}")
        }
    }

    private fun loadTypoBook() {
        val ctx = appContext ?: return
        try {
            val f = File(ctx.filesDir, TYPO_BOOK_FILE)
            if (!f.exists()) return
            val root = Json.parseToJsonElement(f.readText()).jsonObject
            val arr = root["entries"]?.jsonArray ?: return
            val list = ArrayList<T9PersonalTypoBook.Record>(arr.size)
            for (el in arr) {
                val o = el.jsonObject
                val wrong = o["w"]?.jsonPrimitive?.content ?: continue
                val right = o["r"]?.jsonPrimitive?.content ?: ""
                val text = o["t"]?.jsonPrimitive?.content ?: continue
                val pinyin = o["p"]?.jsonPrimitive?.content ?: ""
                val count = o["c"]?.jsonPrimitive?.intOrNull ?: 0
                val ignored = o["ig"]?.jsonPrimitive?.intOrNull ?: 0
                val at = o["at"]?.jsonPrimitive?.longOrNull ?: 0L
                list.add(T9PersonalTypoBook.Record(wrong, right, text, pinyin, count, ignored, at))
            }
            typoBook.loadRecords(list)
            val s = typoBook.stats()
            FileLogger.i(TAG, "loaded t9 typo book: active=${s.activeCount} pending=${s.pendingCount}")
        } catch (e: Throwable) {
            FileLogger.i(TAG, "load t9 typo book failed: ${e.message}")
        }
    }

    private fun persistTypoBook(ctx: Context) {
        try {
            val f = File(ctx.filesDir, TYPO_BOOK_FILE)
            f.parentFile?.mkdirs()
            val arr = buildJsonArray {
                for (r in typoBook.allRecords()) {
                    add(buildJsonObject {
                        put("w", r.wrongDigits)
                        put("r", r.rightDigits)
                        put("t", r.text)
                        put("p", r.pinyin)
                        put("c", r.count)
                        put("ig", r.ignored)
                        put("at", r.updatedAt)
                    })
                }
            }
            f.writeText(buildJsonObject {
                put("v", 1)
                put("entries", arr)
            }.toString())
        } catch (e: Throwable) {
            FileLogger.i(TAG, "persist t9 typo book failed: ${e.message}")
        }
    }

    private fun estimateScale() {
        if (ringTotal < MIN_N_SCALE) return
        val allX = FloatArray(ringTotal)
        val allY = FloatArray(ringTotal)
        var k = 0
        for (i in 0 until KEY_COUNT) {
            val rx = ringX[i]
            val ry = ringY[i]
            for (j in 0 until rx.size) {
                if (k >= allX.size) break
                allX[k] = rx.elementAt(j)
                allY[k] = ry.elementAt(j)
                k++
            }
        }
        if (k < MIN_N_SCALE) return
        val sx = robustScale(allX.copyOf(k))
        val sy = robustScale(allY.copyOf(k))
        scaleX = if (sx in SCALE_MIN..SCALE_MAX) sx else Float.NaN
        scaleY = if (sy in SCALE_MIN..SCALE_MAX) sy else Float.NaN
    }

    private fun robustScale(values: FloatArray): Float {
        if (values.size < MIN_N_SCALE) return Float.NaN
        val med = medianOf(values.copyOf())
        for (i in values.indices) values[i] = abs(values[i] - med)
        return 1.4826f * medianOf(values)
    }

    private fun pooledMedians(): Pair<Float, Float> {
        if (ringTotal < MIN_N_GLOBAL) return Float.NaN to Float.NaN
        val allX = FloatArray(ringTotal)
        val allY = FloatArray(ringTotal)
        var k = 0
        for (i in 0 until KEY_COUNT) {
            val rx = ringX[i]
            val ry = ringY[i]
            for (j in 0 until rx.size) {
                if (k >= allX.size) break
                allX[k] = rx.elementAt(j)
                allY[k] = ry.elementAt(j)
                k++
            }
        }
        return medianOf(allX.copyOf(k)) to medianOf(allY.copyOf(k))
    }

    private fun medianOf(values: FloatArray): Float {
        if (values.isEmpty()) return Float.NaN
        values.sort()
        val m = values.size / 2
        return if (values.size % 2 == 1) values[m] else (values[m - 1] + values[m]) / 2f
    }

    private fun round4(v: Float): Double = Math.round(v * 10000.0) / 10000.0
}
