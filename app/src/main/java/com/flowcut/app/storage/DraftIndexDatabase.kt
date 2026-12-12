package com.flowcut.app.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Lightweight Draft Summary Index abstraction backed by Android's built-in [SQLiteOpenHelper]
 * in production ([DraftIndexDatabase]) and [InMemoryDraftIndexStore] in pure-JVM unit tests.
 *
 * Stores ONLY lightweight summary rows so "My Drafts" / HomeScreen loads in milliseconds
 * without parsing every `project.json` file on disk.
 */
interface DraftIndexStore {
    fun listSummaries(): List<ProjectDraftSummary>
    fun getSummary(projectId: String): ProjectDraftSummary?
    fun upsertSummary(summary: ProjectDraftSummary)
    fun updateTitle(projectId: String, title: String)
    fun updateMissingMedia(projectId: String, hasMissingMedia: Boolean)
    fun deleteSummaries(projectIds: Collection<String>)
    fun replaceAll(summaries: List<ProjectDraftSummary>, activeDraftId: String?)
    fun getActiveDraftId(): String?
    fun setActiveDraftId(projectId: String?)
    fun count(): Int
    fun clearAll()
}

/**
 * Pure-Kotlin in-memory implementation of [DraftIndexStore] for deterministic JVM unit tests
 * and graceful degradation if SQLite storage is temporarily unavailable.
 */
class InMemoryDraftIndexStore : DraftIndexStore {
    private val summaries = LinkedHashMap<String, ProjectDraftSummary>()
    private var activeId: String? = null

    override fun listSummaries(): List<ProjectDraftSummary> =
        summaries.values.sortedByDescending { it.updatedAtMs }

    override fun getSummary(projectId: String): ProjectDraftSummary? = summaries[projectId]

    override fun upsertSummary(summary: ProjectDraftSummary) {
        summaries[summary.id] = summary
    }

    override fun updateTitle(projectId: String, title: String) {
        summaries[projectId]?.let { existing ->
            summaries[projectId] = existing.copy(title = title)
        }
    }

    override fun updateMissingMedia(projectId: String, hasMissingMedia: Boolean) {
        summaries[projectId]?.let { existing ->
            summaries[projectId] = existing.copy(hasMissingMedia = hasMissingMedia)
        }
    }

    override fun deleteSummaries(projectIds: Collection<String>) {
        for (id in projectIds) {
            summaries.remove(id)
        }
        if (activeId in projectIds) {
            activeId = listSummaries().firstOrNull()?.id
        }
    }

    override fun replaceAll(summaries: List<ProjectDraftSummary>, activeDraftId: String?) {
        this.summaries.clear()
        for (s in summaries) {
            this.summaries[s.id] = s
        }
        this.activeId = activeDraftId
    }

    override fun getActiveDraftId(): String? = activeId

    override fun setActiveDraftId(projectId: String?) {
        activeId = projectId
    }

    override fun count(): Int = summaries.size

    override fun clearAll() {
        summaries.clear()
        activeId = null
    }
}

/**
 * Zero-bloat, 100% R8-safe SQLite Draft Summary Index using Android's built-in [SQLiteOpenHelper].
 *
 * Schema (`draft_summaries`):
 * - `project_id` (TEXT PRIMARY KEY)
 * - `title` (TEXT NOT NULL)
 * - `cover_path` (TEXT)
 * - `cover_time_us` (INTEGER NOT NULL DEFAULT 0)
 * - `duration_ms` (INTEGER NOT NULL DEFAULT 0)
 * - `aspect_ratio` (TEXT NOT NULL DEFAULT '9:16')
 * - `clip_count` (INTEGER NOT NULL DEFAULT 0)
 * - `updated_at_ms` (INTEGER NOT NULL DEFAULT 0)
 * - `schema_version` (INTEGER NOT NULL DEFAULT 2)
 * - `has_missing_media` (INTEGER NOT NULL DEFAULT 0)
 */
class DraftIndexDatabase(
    context: Context,
    dbName: String = DATABASE_NAME
) : SQLiteOpenHelper(context.applicationContext, dbName, null, DATABASE_VERSION), DraftIndexStore {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        try {
            db.enableWriteAheadLogging()
        } catch (_: Throwable) {
            // Fall back to default journal mode on constrained filesystems
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_SUMMARIES (
                $COL_PROJECT_ID TEXT PRIMARY KEY NOT NULL,
                $COL_TITLE TEXT NOT NULL,
                $COL_COVER_PATH TEXT,
                $COL_COVER_TIME_US INTEGER NOT NULL DEFAULT 0,
                $COL_DURATION_MS INTEGER NOT NULL DEFAULT 0,
                $COL_ASPECT_RATIO TEXT NOT NULL DEFAULT '9:16',
                $COL_CLIP_COUNT INTEGER NOT NULL DEFAULT 0,
                $COL_UPDATED_AT_MS INTEGER NOT NULL DEFAULT 0,
                $COL_SCHEMA_VERSION INTEGER NOT NULL DEFAULT $CURRENT_DRAFT_SCHEMA_VERSION,
                $COL_HAS_MISSING_MEDIA INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_draft_summaries_updated
            ON $TABLE_SUMMARIES ($COL_UPDATED_AT_MS DESC)
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_META (
                $COL_META_KEY TEXT PRIMARY KEY NOT NULL,
                $COL_META_VALUE TEXT
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Future migrations go here cleanly; v1 is the initial SQLite index schema.
        onCreate(db)
    }

    override fun listSummaries(): List<ProjectDraftSummary> {
        val db = readableDatabase
        val result = ArrayList<ProjectDraftSummary>()
        db.query(
            TABLE_SUMMARIES,
            SUMMARY_COLUMNS,
            null,
            null,
            null,
            null,
            "$COL_UPDATED_AT_MS DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(readSummaryRow(cursor))
            }
        }
        return result
    }

    override fun getSummary(projectId: String): ProjectDraftSummary? {
        val db = readableDatabase
        db.query(
            TABLE_SUMMARIES,
            SUMMARY_COLUMNS,
            "$COL_PROJECT_ID = ?",
            arrayOf(projectId),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            return if (cursor.moveToFirst()) readSummaryRow(cursor) else null
        }
    }

    override fun upsertSummary(summary: ProjectDraftSummary) {
        val db = writableDatabase
        val cv = toContentValues(summary)
        db.insertWithOnConflict(TABLE_SUMMARIES, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun updateTitle(projectId: String, title: String) {
        val db = writableDatabase
        val cv = ContentValues(1).apply {
            put(COL_TITLE, title)
        }
        db.update(TABLE_SUMMARIES, cv, "$COL_PROJECT_ID = ?", arrayOf(projectId))
    }

    override fun updateMissingMedia(projectId: String, hasMissingMedia: Boolean) {
        val db = writableDatabase
        val cv = ContentValues(1).apply {
            put(COL_HAS_MISSING_MEDIA, if (hasMissingMedia) 1 else 0)
        }
        db.update(TABLE_SUMMARIES, cv, "$COL_PROJECT_ID = ?", arrayOf(projectId))
    }

    override fun deleteSummaries(projectIds: Collection<String>) {
        if (projectIds.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in projectIds) {
                db.delete(TABLE_SUMMARIES, "$COL_PROJECT_ID = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun replaceAll(summaries: List<ProjectDraftSummary>, activeDraftId: String?) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE_SUMMARIES, null, null)
            for (summary in summaries) {
                db.insertWithOnConflict(
                    TABLE_SUMMARIES,
                    null,
                    toContentValues(summary),
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            writeMetaLocked(db, META_ACTIVE_DRAFT_ID, activeDraftId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun getActiveDraftId(): String? {
        val db = readableDatabase
        db.query(
            TABLE_META,
            arrayOf(COL_META_VALUE),
            "$COL_META_KEY = ?",
            arrayOf(META_ACTIVE_DRAFT_ID),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) return null
            return cursor.getString(0)?.takeIf { it.isNotBlank() }
        }
    }

    override fun setActiveDraftId(projectId: String?) {
        val db = writableDatabase
        writeMetaLocked(db, META_ACTIVE_DRAFT_ID, projectId)
    }

    override fun count(): Int {
        val db = readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM $TABLE_SUMMARIES", null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    override fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE_SUMMARIES, null, null)
            db.delete(TABLE_META, null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun writeMetaLocked(db: SQLiteDatabase, key: String, value: String?) {
        if (value.isNullOrBlank()) {
            db.delete(TABLE_META, "$COL_META_KEY = ?", arrayOf(key))
        } else {
            val cv = ContentValues(2).apply {
                put(COL_META_KEY, key)
                put(COL_META_VALUE, value)
            }
            db.insertWithOnConflict(TABLE_META, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private fun toContentValues(summary: ProjectDraftSummary): ContentValues =
        ContentValues(10).apply {
            put(COL_PROJECT_ID, summary.id)
            put(COL_TITLE, summary.title)
            if (summary.coverPath != null) {
                put(COL_COVER_PATH, summary.coverPath)
            } else {
                putNull(COL_COVER_PATH)
            }
            put(COL_COVER_TIME_US, summary.coverTimeUs)
            put(COL_DURATION_MS, summary.totalDurationMs)
            put(COL_ASPECT_RATIO, summary.aspectRatioLabel)
            put(COL_CLIP_COUNT, summary.clipCount)
            put(COL_UPDATED_AT_MS, summary.updatedAtMs)
            put(COL_SCHEMA_VERSION, summary.schemaVersion)
            put(COL_HAS_MISSING_MEDIA, if (summary.hasMissingMedia) 1 else 0)
        }

    private fun readSummaryRow(cursor: android.database.Cursor): ProjectDraftSummary =
        ProjectDraftSummary(
            id = cursor.getString(0),
            title = cursor.getString(1),
            coverPath = if (cursor.isNull(2)) null else cursor.getString(2),
            coverTimeUs = cursor.getLong(3),
            totalDurationMs = cursor.getLong(4),
            aspectRatioLabel = cursor.getString(5) ?: "9:16",
            clipCount = cursor.getInt(6),
            updatedAtMs = cursor.getLong(7),
            schemaVersion = cursor.getInt(8),
            hasMissingMedia = cursor.getInt(9) != 0
        )

    companion object {
        const val DATABASE_NAME: String = "flowcut_draft_index.db"
        const val DATABASE_VERSION: Int = 1

        private const val TABLE_SUMMARIES = "draft_summaries"
        private const val TABLE_META = "draft_meta"

        private const val COL_PROJECT_ID = "project_id"
        private const val COL_TITLE = "title"
        private const val COL_COVER_PATH = "cover_path"
        private const val COL_COVER_TIME_US = "cover_time_us"
        private const val COL_DURATION_MS = "duration_ms"
        private const val COL_ASPECT_RATIO = "aspect_ratio"
        private const val COL_CLIP_COUNT = "clip_count"
        private const val COL_UPDATED_AT_MS = "updated_at_ms"
        private const val COL_SCHEMA_VERSION = "schema_version"
        private const val COL_HAS_MISSING_MEDIA = "has_missing_media"

        private const val COL_META_KEY = "meta_key"
        private const val COL_META_VALUE = "meta_value"
        private const val META_ACTIVE_DRAFT_ID = "active_draft_id"

        private val SUMMARY_COLUMNS = arrayOf(
            COL_PROJECT_ID,
            COL_TITLE,
            COL_COVER_PATH,
            COL_COVER_TIME_US,
            COL_DURATION_MS,
            COL_ASPECT_RATIO,
            COL_CLIP_COUNT,
            COL_UPDATED_AT_MS,
            COL_SCHEMA_VERSION,
            COL_HAS_MISSING_MEDIA
        )
    }
}
