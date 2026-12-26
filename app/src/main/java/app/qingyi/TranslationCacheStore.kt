package app.qingyi

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 本地 48 小时不加密持久化缓存（SQLite WAL + 内存 LRU + 批量防抖 TTL 续期 + HMAC 包名预热）。
 * - 滑动 48h TTL + 7 天绝对最长寿命 + 5000 条上限 + 4MB 字节预算上限；
 * - 严禁每帧写盘：命中续期攒批后台定时落盘；
 * - 损坏自愈：捕获 SQLiteException 后删库重建或平滑退化到内存 LRU，绝不崩溃或阻塞绘制；
 * - 隐私信号：密码框 / FLAG_SECURE 时跳过落盘与预热，包名仅存带安装随机盐的 HMAC-SHA256。
 */
internal data class CachedTranslation(
    val keyHash: String,
    val normKey: String,
    val contextSig: String,
    val zhText: String,
    val pkgHmac: String?,
    val createdAt: Long,
    val lastUsedAt: Long,
    val byteSize: Int
)

internal interface CacheDiskBackend {
    fun get(keyHash: String, expectedNormKey: String, expectedContextSig: String, nowMs: Long, slidingTtlMs: Long, maxLifetimeMs: Long): CachedTranslation?
    fun put(entry: CachedTranslation, nowMs: Long, slidingTtlMs: Long, maxLifetimeMs: Long, maxRows: Int, maxBytes: Long)
    fun batchTouch(touches: Map<String, Long>)
    fun prewarmByPkg(pkgHmac: String, contextSig: String, limit: Int, nowMs: Long, slidingTtlMs: Long, maxLifetimeMs: Long): List<CachedTranslation>
    fun prune(nowMs: Long, slidingTtlMs: Long, maxLifetimeMs: Long, maxRows: Int, maxBytes: Long): Int
    fun clearAll(): Int
    fun count(): Int
    fun totalBytes(): Long
    fun close()
}

internal interface SaltStore {
    fun getOrCreateSalt(): ByteArray
    fun rotateSalt(): ByteArray
}

internal object HmacPkgHasher {
    fun hmacSha256Hex(salt: ByteArray, pkg: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val digest = mac.doFinal(pkg.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        val hex = "0123456789abcdef"
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(hex[v ushr 4])
            sb.append(hex[v and 0x0F])
        }
        return sb.toString()
    }
}

internal class PrefsSaltStore(context: Context) : SaltStore {
    private val sp = context.applicationContext.getSharedPreferences("cache_salt", Context.MODE_PRIVATE)
    private val rng = SecureRandom()

    @Synchronized
    override fun getOrCreateSalt(): ByteArray {
        val existing = sp.getString("hmac_salt_hex", null)
        if (existing != null && existing.length == 64) {
            return hexToBytes(existing)
        }
        return rotateSalt()
    }

    @Synchronized
    override fun rotateSalt(): ByteArray {
        val bytes = ByteArray(32)
        rng.nextBytes(bytes)
        sp.edit().putString("hmac_salt_hex", bytesToHex(bytes)).apply()
        return bytes
    }

    companion object {
        private const val HEX = "0123456789abcdef"
        internal fun bytesToHex(bytes: ByteArray): String {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append(HEX[v ushr 4])
                sb.append(HEX[v and 0x0F])
            }
            return sb.toString()
        }

        internal fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }
}

/**
 * 可测试、带崩溃自愈与内存 LRU 的持久化缓存协调器。
 */
internal class TranslationCacheManager(
    private val backend: CacheDiskBackend,
    private val saltStore: SaltStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
    val slidingTtlMs: Long = 48L * 3600L * 1000L,
    val maxLifetimeMs: Long = 7L * 24L * 3600L * 1000L,
    val maxRows: Int = 5000,
    val maxBytes: Long = 4L * 1024L * 1024L,
    val memoryLruCap: Int = 1000,
    val touchFlushThreshold: Int = 32,
    val prewarmLimit: Int = 50,
    private val scheduler: ScheduledExecutorService? = null
) {
    private val lruLock = Any()
    private val memoryLru = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > memoryLruCap
    }
    private val pendingTouches = ConcurrentHashMap<String, Long>()
    @Volatile private var degradedToMemoryOnly = false
    @Volatile private var lastPrewarmedPkg: String? = null
    @Volatile private var lastPrewarmedSig: String? = null

    var diskHits = 0; private set
    var diskMisses = 0; private set
    var diskWriteOk = 0; private set
    var diskWriteFail = 0; private set
    var memoryHits = 0; private set
    var prewarmLoaded = 0; private set
    var sensitiveSkips = 0; private set
    var recoveryCount = 0; private set

    init {
        scheduler?.scheduleWithFixedDelay({
            runCatching { flushPendingTouches() }
        }, 30, 30, TimeUnit.SECONDS)
    }

    fun isDegraded(): Boolean = degradedToMemoryOnly

    fun memorySize(): Int = synchronized(lruLock) { memoryLru.size }

    fun pendingTouchCount(): Int = pendingTouches.size

    fun memoryGet(normKey: String, contextSig: String): String? {
        val hash = CacheKeys.cacheKeyHash(normKey, contextSig)
        return synchronized(lruLock) { memoryLru[hash] }?.also { memoryHits++ }
    }

    fun memoryPut(normKey: String, contextSig: String, zh: String) {
        val hash = CacheKeys.cacheKeyHash(normKey, contextSig)
        synchronized(lruLock) { memoryLru[hash] = zh }
    }

    /**
     * 统一精确检索：先内存 LRU，再磁盘 SQLite（命中后回填内存并排队防抖续期，不立即写盘）。
     */
    fun getExact(normKey: String, contextSig: String): String? {
        val hash = CacheKeys.cacheKeyHash(normKey, contextSig)
        synchronized(lruLock) { memoryLru[hash] }?.let {
            memoryHits++
            queueTouch(hash)
            return it
        }
        if (degradedToMemoryOnly) return null
        val hit = runSafely("get") {
            backend.get(hash, normKey, contextSig, clock(), slidingTtlMs, maxLifetimeMs)
        }
        if (hit == null) {
            diskMisses++
            return null
        }
        diskHits++
        synchronized(lruLock) { memoryLru[hash] = hit.zhText }
        queueTouch(hash)
        return hit.zhText
    }

    /**
     * 写入精确译文（仅接受严格无损 normKey；严禁写入 fuzzy 别名；敏感场景跳过落盘）。
     */
    fun putExact(
        normKey: String,
        contextSig: String,
        zhText: String,
        pkgName: String?,
        isSensitive: Boolean
    ): Boolean {
        if (normKey.isEmpty() || zhText.isEmpty()) return false
        val hash = CacheKeys.cacheKeyHash(normKey, contextSig)
        if (isSensitive) {
            sensitiveSkips++
            // 敏感场景（密码框 / FLAG_SECURE）绝不落盘
            return false
        }
        synchronized(lruLock) { memoryLru[hash] = zhText }
        if (degradedToMemoryOnly) {
            diskWriteFail++
            return false
        }
        val now = clock()
        val pkgHmac = pkgName?.takeIf { it.isNotBlank() }?.let {
            HmacPkgHasher.hmacSha256Hex(saltStore.getOrCreateSalt(), it)
        }
        val bytes = normKey.toByteArray(Charsets.UTF_8).size +
            zhText.toByteArray(Charsets.UTF_8).size +
            contextSig.length + (pkgHmac?.length ?: 0) + 64
        val entry = CachedTranslation(
            keyHash = hash,
            normKey = normKey,
            contextSig = contextSig,
            zhText = zhText,
            pkgHmac = pkgHmac,
            createdAt = now,
            lastUsedAt = now,
            byteSize = bytes
        )
        val ok = runSafely("put") {
            backend.put(entry, now, slidingTtlMs, maxLifetimeMs, maxRows, maxBytes)
            true
        } == true
        if (ok) diskWriteOk++ else diskWriteFail++
        return ok
    }

    private fun queueTouch(keyHash: String) {
        pendingTouches[keyHash] = clock()
        if (pendingTouches.size >= touchFlushThreshold) {
            val sched = scheduler
            if (sched != null && !sched.isShutdown) {
                runCatching { sched.execute { flushPendingTouches() } }
            }
        }
    }

    fun flushPendingTouches(): Int {
        if (degradedToMemoryOnly || pendingTouches.isEmpty()) return 0
        val snapshot = HashMap<String, Long>(pendingTouches.size)
        val iter = pendingTouches.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            snapshot[e.key] = e.value
            iter.remove()
        }
        if (snapshot.isEmpty()) return 0
        runSafely("batchTouch") { backend.batchTouch(snapshot) }
        return snapshot.size
    }

    /**
     * 按应用包名（仅存 HMAC 指纹）预热最近 <= 50 条精确缓存进内存 LRU。
     * 只读：不发翻译请求、不做跨应用 fuzzy、不抢占当前屏幕任务。
     */
    /** 返回 -1 表示本次因同包已预热/敏感/降级而跳过，返回 >= 0（含 0）表示实际执行了磁盘预热并加载了多少条。 */
    fun prewarmForPackageDetailed(pkgName: String?, contextSig: String, isSensitive: Boolean): Int {
        if (pkgName.isNullOrBlank()) return -1
        if (isSensitive) {
            sensitiveSkips++
            return -1
        }
        if (degradedToMemoryOnly) return -1
        if (pkgName == lastPrewarmedPkg && contextSig == lastPrewarmedSig) return -1
        lastPrewarmedPkg = pkgName
        lastPrewarmedSig = contextSig
        val pkgHmac = HmacPkgHasher.hmacSha256Hex(saltStore.getOrCreateSalt(), pkgName)
        val rows = runSafely("prewarm") {
            backend.prewarmByPkg(pkgHmac, contextSig, prewarmLimit, clock(), slidingTtlMs, maxLifetimeMs)
        } ?: return 0
        var loaded = 0
        synchronized(lruLock) {
            for (r in rows) {
                if (!memoryLru.containsKey(r.keyHash)) {
                    memoryLru[r.keyHash] = r.zhText
                    loaded++
                }
            }
        }
        prewarmLoaded += loaded
        return loaded
    }

    fun prewarmForPackage(pkgName: String?, contextSig: String, isSensitive: Boolean): Int =
        prewarmForPackageDetailed(pkgName, contextSig, isSensitive).coerceAtLeast(0)

    fun diskStats(): Pair<Int, Long> {
        if (degradedToMemoryOnly) return 0 to 0L
        val cnt = runSafely("count") { backend.count() } ?: 0
        val bytes = runSafely("totalBytes") { backend.totalBytes() } ?: 0L
        return cnt to bytes
    }

    fun clearAll(): Int {
        pendingTouches.clear()
        lastPrewarmedPkg = null
        lastPrewarmedSig = null
        val memCount = synchronized(lruLock) { val n = memoryLru.size; memoryLru.clear(); n }
        saltStore.rotateSalt()
        val diskCount = runSafely("clearAll") { backend.clearAll() } ?: 0
        degradedToMemoryOnly = false
        return maxOf(memCount, diskCount)
    }

    fun close() {
        runCatching { flushPendingTouches() }
        runCatching { backend.close() }
    }

    private fun <T> runSafely(op: String, block: () -> T): T? {
        return try {
            block()
        } catch (e: Exception) {
            recoveryCount++
            runCatching { L.e("缓存", "持久化缓存操作 $op 异常，尝试安全降级/恢复", e) }
            try {
                backend.clearAll()
            } catch (_: Exception) {
                degradedToMemoryOnly = true
            }
            null
        }
    }
}

/**
 * Android SQLite (WAL) 不加密持久化后端。
 */
internal class SqliteCacheBackend(private val appContext: Context) : CacheDiskBackend {
    companion object {
        const val DB_NAME = "translation_cache.db"
        private const val TABLE = "translations"
    }

    private val lock = Any()
    private var helper: Helper = createHelper()

    private fun createHelper(): Helper {
        val errHandler = DatabaseErrorHandler { dbObj ->
            runCatching { L.i("缓存", "检测到 SQLite 损坏，自动删库重建") }
            runCatching { SQLiteDatabase.deleteDatabase(File(dbObj.path)) }
        }
        return Helper(appContext, errHandler)
    }

    private class Helper(c: Context, errHandler: DatabaseErrorHandler) :
        SQLiteOpenHelper(c, DB_NAME, null, CacheKeys.CACHE_SCHEMA_VERSION, errHandler) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            runCatching { db.enableWriteAheadLogging() }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE (
                    key_hash TEXT PRIMARY KEY NOT NULL,
                    norm_key TEXT NOT NULL,
                    context_sig TEXT NOT NULL,
                    zh_text TEXT NOT NULL,
                    pkg_hmac TEXT,
                    created_at INTEGER NOT NULL,
                    last_used_at INTEGER NOT NULL,
                    byte_size INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_translations_last_used ON $TABLE(last_used_at)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_translations_pkg_recent ON $TABLE(pkg_hmac, last_used_at DESC)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS $TABLE")
            onCreate(db)
        }
    }

    private fun <T> withDb(write: Boolean, block: (SQLiteDatabase) -> T): T {
        synchronized(lock) {
            return try {
                val db = if (write) helper.writableDatabase else helper.readableDatabase
                block(db)
            } catch (e: SQLiteException) {
                runCatching { helper.close() }
                runCatching { appContext.deleteDatabase(DB_NAME) }
                helper = createHelper()
                val db = if (write) helper.writableDatabase else helper.readableDatabase
                block(db)
            }
        }
    }

    override fun get(
        keyHash: String,
        expectedNormKey: String,
        expectedContextSig: String,
        nowMs: Long,
        slidingTtlMs: Long,
        maxLifetimeMs: Long
    ): CachedTranslation? = withDb(write = false) { db ->
        db.rawQuery(
            "SELECT key_hash, norm_key, context_sig, zh_text, pkg_hmac, created_at, last_used_at, byte_size FROM $TABLE WHERE key_hash = ?",
            arrayOf(keyHash)
        ).use { c ->
            if (!c.moveToFirst()) return@withDb null
            val normKey = c.getString(1)
            val ctxSig = c.getString(2)
            if (normKey != expectedNormKey || ctxSig != expectedContextSig) return@withDb null
            val createdAt = c.getLong(5)
            val lastUsedAt = c.getLong(6)
            if (nowMs - lastUsedAt > slidingTtlMs || nowMs - createdAt > maxLifetimeMs) return@withDb null
            CachedTranslation(
                keyHash = c.getString(0),
                normKey = normKey,
                contextSig = ctxSig,
                zhText = c.getString(3),
                pkgHmac = if (c.isNull(4)) null else c.getString(4),
                createdAt = createdAt,
                lastUsedAt = lastUsedAt,
                byteSize = c.getInt(7)
            )
        }
    }

    override fun put(
        entry: CachedTranslation,
        nowMs: Long,
        slidingTtlMs: Long,
        maxLifetimeMs: Long,
        maxRows: Int,
        maxBytes: Long
    ) = withDb(write = true) { db ->
        db.beginTransaction()
        try {
            db.execSQL(
                """
                INSERT OR REPLACE INTO $TABLE
                (key_hash, norm_key, context_sig, zh_text, pkg_hmac, created_at, last_used_at, byte_size)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf<Any?>(
                    entry.keyHash,
                    entry.normKey,
                    entry.contextSig,
                    entry.zhText,
                    entry.pkgHmac,
                    entry.createdAt,
                    entry.lastUsedAt,
                    entry.byteSize
                )
            )
            pruneInternal(db, nowMs, slidingTtlMs, maxLifetimeMs, maxRows, maxBytes)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun batchTouch(touches: Map<String, Long>) = withDb(write = true) { db ->
        if (touches.isEmpty()) return@withDb
        db.beginTransaction()
        try {
            val stmt = db.compileStatement("UPDATE $TABLE SET last_used_at = ? WHERE key_hash = ? AND last_used_at < ?")
            try {
                for ((k, ts) in touches) {
                    stmt.bindLong(1, ts)
                    stmt.bindString(2, k)
                    stmt.bindLong(3, ts)
                    stmt.executeUpdateDelete()
                    stmt.clearBindings()
                }
            } finally {
                stmt.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun prewarmByPkg(
        pkgHmac: String,
        contextSig: String,
        limit: Int,
        nowMs: Long,
        slidingTtlMs: Long,
        maxLifetimeMs: Long
    ): List<CachedTranslation> = withDb(write = false) { db ->
        val minLastUsed = nowMs - slidingTtlMs
        val minCreated = nowMs - maxLifetimeMs
        val out = ArrayList<CachedTranslation>(minOf(limit, 64))
        db.rawQuery(
            """
            SELECT key_hash, norm_key, context_sig, zh_text, pkg_hmac, created_at, last_used_at, byte_size
            FROM $TABLE
            WHERE pkg_hmac = ? AND context_sig = ? AND last_used_at >= ? AND created_at >= ?
            ORDER BY last_used_at DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(pkgHmac, contextSig, minLastUsed.toString(), minCreated.toString(), limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    CachedTranslation(
                        keyHash = c.getString(0),
                        normKey = c.getString(1),
                        contextSig = c.getString(2),
                        zhText = c.getString(3),
                        pkgHmac = if (c.isNull(4)) null else c.getString(4),
                        createdAt = c.getLong(5),
                        lastUsedAt = c.getLong(6),
                        byteSize = c.getInt(7)
                    )
                )
            }
        }
        out
    }

    override fun prune(nowMs: Long, slidingTtlMs: Long, maxLifetimeMs: Long, maxRows: Int, maxBytes: Long): Int =
        withDb(write = true) { db ->
            db.beginTransaction()
            try {
                val deleted = pruneInternal(db, nowMs, slidingTtlMs, maxLifetimeMs, maxRows, maxBytes)
                db.setTransactionSuccessful()
                deleted
            } finally {
                db.endTransaction()
            }
        }

    private fun pruneInternal(
        db: SQLiteDatabase,
        nowMs: Long,
        slidingTtlMs: Long,
        maxLifetimeMs: Long,
        maxRows: Int,
        maxBytes: Long
    ): Int {
        var deleted = 0
        val minLastUsed = nowMs - slidingTtlMs
        val minCreated = nowMs - maxLifetimeMs
        deleted += db.delete(
            TABLE,
            "last_used_at < ? OR created_at < ?",
            arrayOf(minLastUsed.toString(), minCreated.toString())
        )
        val totalRows = queryLong(db, "SELECT COUNT(*) FROM $TABLE").toInt()
        if (totalRows > maxRows) {
            val excess = totalRows - maxRows
            db.execSQL(
                "DELETE FROM $TABLE WHERE key_hash IN (SELECT key_hash FROM $TABLE ORDER BY last_used_at ASC LIMIT ?)",
                arrayOf<Any>(excess)
            )
            deleted += excess
        }
        var curBytes = queryLong(db, "SELECT COALESCE(SUM(byte_size), 0) FROM $TABLE")
        while (curBytes > maxBytes) {
            val before = queryLong(db, "SELECT COUNT(*) FROM $TABLE")
            if (before <= 0) break
            db.execSQL(
                "DELETE FROM $TABLE WHERE key_hash IN (SELECT key_hash FROM $TABLE ORDER BY last_used_at ASC LIMIT 64)"
            )
            val after = queryLong(db, "SELECT COUNT(*) FROM $TABLE")
            if (after >= before) break
            deleted += (before - after).toInt()
            curBytes = queryLong(db, "SELECT COALESCE(SUM(byte_size), 0) FROM $TABLE")
        }
        return deleted
    }

    private fun queryLong(db: SQLiteDatabase, sql: String): Long =
        db.rawQuery(sql, null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    override fun clearAll(): Int = withDb(write = true) { db ->
        db.delete(TABLE, null, null)
    }

    override fun count(): Int = withDb(write = false) { db ->
        queryLong(db, "SELECT COUNT(*) FROM $TABLE").toInt()
    }

    override fun totalBytes(): Long = withDb(write = false) { db ->
        queryLong(db, "SELECT COALESCE(SUM(byte_size), 0) FROM $TABLE")
    }

    override fun close() {
        synchronized(lock) { runCatching { helper.close() } }
    }
}

internal object TranslationCacheStore {
    @Volatile private var instance: TranslationCacheManager? = null
    private val bgExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "qingyi-cache-io").apply { isDaemon = true }
    }

    fun getInstance(context: Context): TranslationCacheManager {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: TranslationCacheManager(
                backend = SqliteCacheBackend(context.applicationContext),
                saltStore = PrefsSaltStore(context.applicationContext),
                scheduler = bgExecutor
            ).also { instance = it }
        }
    }

    fun executeBackground(task: () -> Unit) {
        if (!bgExecutor.isShutdown) {
            runCatching { bgExecutor.execute(task) }
        }
    }
}
