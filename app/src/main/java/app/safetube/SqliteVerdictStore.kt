package app.safetube

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.safetube.core.Decision
import app.safetube.core.Score
import app.safetube.core.Verdict
import app.safetube.core.VerdictStore
import app.safetube.core.VideoInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** On-device cache of decisions, so each video is checked by the AI only once per set of rules. */
class SqliteVerdictStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "verdicts.db", null, 4), VerdictStore {

    private val cacheLock = ReentrantReadWriteLock()
    private var mutationEpoch = 0L
    private val scoreCache = ConcurrentHashMap<String, Score>()
    private val overrideCache = ConcurrentHashMap<String, Verdict>()
    private val overrideMissing = ConcurrentHashMap.newKeySet<String>()
    private val videoInfoCache = ConcurrentHashMap<String, VideoInfo>()

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    /**
     * Preloads overrides, recent scores for the active rules, and recent video metadata into RAM
     * on a background thread while the WebView is still loading YouTube, avoiding cold per-card
     * SQLite reads on Fire tablets.
     */
    /** Drops in-memory caches (e.g., when ParentActivity modified overrides or cleared decisions). */
    fun invalidateCache() {
        cacheLock.write {
            mutationEpoch++
            scoreCache.clear()
            overrideCache.clear()
            overrideMissing.clear()
            videoInfoCache.clear()
        }
    }

    fun warmUp(configHash: String) {
        try {
            val startEpoch = cacheLock.read { mutationEpoch }
            val db = readableDatabase
            val loadedOverrides = ArrayList<Pair<String, Verdict>>()
            db.rawQuery("SELECT id, verdict FROM overrides LIMIT ?", arrayOf(WARMUP_LIMIT.toString())).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val verdict = Verdict.entries.firstOrNull { v -> v.name == c.getString(1) } ?: continue
                    loadedOverrides += id to verdict
                }
            }
            val loadedScores = ArrayList<Pair<String, Score>>()
            db.rawQuery(
                "SELECT id, p, reason FROM scores WHERE hash = ? ORDER BY ts DESC LIMIT ?",
                arrayOf(configHash, WARMUP_LIMIT.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    loadedScores += "$configHash/$id" to Score(id, c.getDouble(1), c.getString(2) ?: "")
                }
            }
            val loadedInfo = ArrayList<Pair<String, VideoInfo>>()
            db.rawQuery(
                "SELECT id, title, channel, channelId, context FROM video_metadata LIMIT ?",
                arrayOf(WARMUP_LIMIT.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val title = c.getString(1) ?: ""
                    if (title.isBlank()) continue
                    loadedInfo += id to VideoInfo(
                        id, title, c.getString(2) ?: "", c.getString(4) ?: "", c.getString(3) ?: "",
                    )
                }
            }
            cacheLock.write {
                if (mutationEpoch != startEpoch) return
                for ((id, verdict) in loadedOverrides) {
                    if (overrideCache.size >= MAX_MEM_CACHE) break
                    if (!overrideMissing.contains(id)) overrideCache.putIfAbsent(id, verdict)
                }
                for ((key, score) in loadedScores) {
                    if (scoreCache.size >= MAX_MEM_CACHE) break
                    scoreCache.putIfAbsent(key, score)
                }
                for ((id, info) in loadedInfo) {
                    if (videoInfoCache.size >= MAX_MEM_CACHE) break
                    videoInfoCache.putIfAbsent(id, info)
                }
            }
        } catch (_: Exception) {
            // Warm-up is purely an optimization; normal lazy reads remain authoritative.
        }
    }

    data class HiddenVideo(
        val id: String,
        val title: String,
        val channel: String,
        val reason: String,
        val score: Double?,
        val source: String = "SAVED",
    )

    data class Watched(val id: String, val title: String, val channel: String, val channelId: String, val ts: Long)

    /** A video the parent (or, if allowed, the child) hid or allowed by hand. by is "parent" or "child". */
    data class ParentChoice(val id: String, val title: String, val verdict: Verdict, val by: String)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE scores (id TEXT NOT NULL, hash TEXT NOT NULL, p REAL NOT NULL, reason TEXT, " +
                "title TEXT, ts INTEGER NOT NULL, PRIMARY KEY (id, hash))"
        )
        db.execSQL(
            "CREATE TABLE overrides (id TEXT PRIMARY KEY, verdict TEXT NOT NULL, title TEXT, ts INTEGER NOT NULL, " +
                "who TEXT NOT NULL DEFAULT 'parent')"
        )
        db.execSQL(
            "CREATE TABLE hidden (id TEXT PRIMARY KEY, title TEXT, channel TEXT, reason TEXT, p REAL, ts INTEGER NOT NULL, source TEXT)"
        )
        createHistory(db)
        createMetadata(db)
    }

    private fun createMetadata(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS video_metadata (id TEXT PRIMARY KEY, title TEXT, channel TEXT, channelId TEXT, context TEXT)")
    }

    private fun queryVideoInfoLocked(id: String): VideoInfo? =
        readableDatabase.rawQuery(
            "SELECT title, channel, channelId, context FROM video_metadata WHERE id = ?", arrayOf(id)
        ).use { c -> if (c.moveToFirst()) VideoInfo(id, c.getString(0) ?: "", c.getString(1) ?: "", c.getString(3) ?: "", c.getString(2) ?: "") else null }

    private fun mergeVideoInfo(existing: VideoInfo?, incoming: VideoInfo): VideoInfo =
        if (existing == null) incoming
        else incoming.copy(
            title = incoming.title.ifBlank { existing.title },
            channel = incoming.channel.ifBlank { existing.channel },
            channelId = incoming.channelId.ifBlank { existing.channelId },
            context = incoming.context.ifBlank { existing.context },
        )

    private fun rememberVideoLocked(video: VideoInfo) {
        val existing = videoInfoCache[video.id] ?: queryVideoInfoLocked(video.id)
        val merged = mergeVideoInfo(existing, video)
        writableDatabase.insertWithOnConflict("video_metadata", null, ContentValues().apply {
            put("id", merged.id); put("title", merged.title); put("channel", merged.channel)
            put("channelId", merged.channelId); put("context", merged.context)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        if (merged.title.isNotBlank()) {
            if (videoInfoCache.size >= MAX_MEM_CACHE) videoInfoCache.clear()
            videoInfoCache[merged.id] = merged
        }
    }

    override fun cachedVideoInfo(id: String): VideoInfo? = videoInfo(id)

    fun videoInfo(id: String): VideoInfo? = cacheLock.read {
        videoInfoCache[id]?.let { return it }
        val found = queryVideoInfoLocked(id)
        if (found != null && found.title.isNotBlank()) {
            if (videoInfoCache.size >= MAX_MEM_CACHE) videoInfoCache.clear()
            videoInfoCache[id] = found
        }
        found
    }

    private fun createHistory(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS history (id TEXT PRIMARY KEY, title TEXT, channel TEXT, channelId TEXT, ts INTEGER NOT NULL)"
        )
    }

    /** Remembers a watched video for the parent's list; the newest 300 are kept. */
    fun recordWatched(v: Watched) {
        val db = writableDatabase
        db.insertWithOnConflict(
            "history", null,
            ContentValues().apply {
                put("id", v.id); put("title", v.title); put("channel", v.channel)
                put("channelId", v.channelId); put("ts", v.ts)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        db.execSQL("DELETE FROM history WHERE id NOT IN (SELECT id FROM history ORDER BY ts DESC LIMIT 300)")
    }

    fun history(limit: Int = 100): List<Watched> =
        readableDatabase.rawQuery("SELECT id, title, channel, channelId, ts FROM history ORDER BY ts DESC LIMIT $limit", null).use {
            val out = ArrayList<Watched>()
            while (it.moveToNext()) {
                out += Watched(it.getString(0), it.getString(1) ?: "", it.getString(2) ?: "", it.getString(3) ?: "", it.getLong(4))
            }
            out
        }

    fun clearHistory() {
        writableDatabase.delete("history", null, null)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE overrides ADD COLUMN who TEXT NOT NULL DEFAULT 'parent'")
        if (oldVersion < 3) createHistory(db)
        if (oldVersion < 4) {
            createMetadata(db)
            db.execSQL("ALTER TABLE hidden ADD COLUMN source TEXT")
        }
    }

    override fun cachedScore(id: String, configHash: String): Score? = cacheLock.read {
        val key = "$configHash/$id"
        scoreCache[key]?.let { return it }
        val found = readableDatabase.rawQuery("SELECT p, reason FROM scores WHERE id = ? AND hash = ?", arrayOf(id, configHash)).use {
            if (it.moveToFirst()) Score(id, it.getDouble(0), it.getString(1) ?: "") else null
        }
        if (found != null) {
            if (scoreCache.size >= MAX_MEM_CACHE) scoreCache.clear()
            scoreCache[key] = found
        }
        found
    }

    override fun saveScore(score: Score, configHash: String, video: VideoInfo) {
        cacheLock.write {
            mutationEpoch++
            rememberVideoLocked(video)
            writableDatabase.insertWithOnConflict(
                "scores", null,
                ContentValues().apply {
                    put("id", score.id)
                    put("hash", configHash)
                    put("p", score.p)
                    put("reason", score.reason)
                    put("title", video.title)
                    put("ts", System.currentTimeMillis())
                },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            if (scoreCache.size >= MAX_MEM_CACHE) scoreCache.clear()
            scoreCache["$configHash/${score.id}"] = score
        }
    }

    override fun override(id: String): Verdict? = cacheLock.read {
        overrideCache[id]?.let { return it }
        if (overrideMissing.contains(id)) return null
        val found = readableDatabase.rawQuery("SELECT verdict FROM overrides WHERE id = ?", arrayOf(id)).use {
            if (it.moveToFirst()) Verdict.entries.firstOrNull { v -> v.name == it.getString(0) } else null
        }
        if (found != null) {
            if (overrideCache.size >= MAX_MEM_CACHE) overrideCache.clear()
            overrideCache[id] = found
        } else {
            if (overrideMissing.size >= MAX_MEM_CACHE) overrideMissing.clear()
            overrideMissing.add(id)
        }
        found
    }

    override fun setOverride(id: String, verdict: Verdict?) = setOverride(id, verdict, null)

    fun setOverride(id: String, verdict: Verdict?, title: String?, by: String = "parent") {
        cacheLock.write {
            mutationEpoch++
            if (verdict == null) {
                writableDatabase.delete("overrides", "id = ?", arrayOf(id))
                overrideCache.remove(id)
                if (overrideMissing.size >= MAX_MEM_CACHE) overrideMissing.clear()
                overrideMissing.add(id)
                return@write
            }
            writableDatabase.insertWithOnConflict(
                "overrides", null,
                ContentValues().apply {
                    put("id", id)
                    put("verdict", verdict.name)
                    put("title", title ?: titleFor(id))
                    put("ts", System.currentTimeMillis())
                    put("who", by)
                },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            if (verdict == Verdict.ALLOW) writableDatabase.delete("hidden", "id = ?", arrayOf(id))
            overrideMissing.remove(id)
            if (overrideCache.size >= MAX_MEM_CACHE) overrideCache.clear()
            overrideCache[id] = verdict
        }
    }

    override fun recordHidden(video: VideoInfo, decision: Decision) {
        cacheLock.write {
            rememberVideoLocked(video)
            writableDatabase.insertWithOnConflict(
                "hidden", null,
                ContentValues().apply {
                    put("id", video.id)
                    put("title", video.title)
                    put("channel", video.channel)
                    put("reason", decision.reason)
                    put("source", decision.source.name)
                    if (decision.score != null) put("p", decision.score) else putNull("p")
                    put("ts", System.currentTimeMillis())
                },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
        }
    }

    fun recentlyHidden(limit: Int = 100): List<HiddenVideo> =
        readableDatabase.rawQuery(
            "SELECT id, title, channel, reason, p, source FROM hidden ORDER BY ts DESC LIMIT $limit", null
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        HiddenVideo(
                            c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "",
                            if (c.isNull(4)) null else c.getDouble(4), c.getString(5) ?: "SAVED",
                        )
                    )
                }
            }
        }

    fun parentChoices(): List<ParentChoice> =
        readableDatabase.rawQuery("SELECT id, title, verdict, who FROM overrides ORDER BY ts DESC", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val v = Verdict.entries.firstOrNull { it.name == c.getString(2) } ?: continue
                    add(ParentChoice(c.getString(0), c.getString(1) ?: "", v, c.getString(3) ?: "parent"))
                }
            }
        }

    fun hiddenSince(ts: Long): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM hidden WHERE ts >= ?", arrayOf(ts.toString())).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    /** Forget AI scores and the hidden list (parent choices are kept). */
    fun clearDecisions() {
        cacheLock.write {
            mutationEpoch++
            writableDatabase.delete("scores", null, null)
            writableDatabase.delete("hidden", null, null)
            scoreCache.clear()
        }
    }

    companion object {
        private const val MAX_MEM_CACHE = 2000
        private const val WARMUP_LIMIT = 1000
    }

    private fun titleFor(id: String): String? =
        readableDatabase.rawQuery(
            "SELECT title FROM hidden WHERE id = ? UNION ALL SELECT title FROM scores WHERE id = ? LIMIT 1",
            arrayOf(id, id),
        ).use { if (it.moveToFirst()) it.getString(0) else null }
}
