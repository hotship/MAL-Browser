package com.shixu.minibrowser.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class BrowserDatabase(private val context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE browser_state (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                last_url TEXT,
                last_chromium INTEGER
            )
            """.trimIndent()
        )
        db.execSQL("INSERT INTO browser_state(id, last_url) VALUES(1, NULL)")
        createShortcutTable(db)
        createWebsiteTables(db)
        createShortcutTombstoneTable(db)
        createSiteMetadataTable(db)
        createLegacyPages(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 只做增量迁移，避免升级时破坏 WebView 登录态和已有网页数据。
        if (oldVersion < 2) createWebsiteTables(db)
        if (oldVersion < 3) createShortcutTombstoneTable(db)
        if (oldVersion < 5) createSiteMetadataTable(db)
        if (oldVersion in 2..3) {
            db.execSQL("ALTER TABLE saved_website ADD COLUMN sort_order INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE saved_website SET sort_order = id WHERE sort_order = 0")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_saved_website_sort ON saved_website(sort_order)")
        }
        if (oldVersion < 7) db.execSQL("ALTER TABLE browser_state ADD COLUMN last_chromium INTEGER")
        if (oldVersion < 6) {
            createLegacyPages(db)
            db.rawQuery("""
                SELECT url FROM saved_website UNION SELECT url FROM website_shortcut
                UNION SELECT last_url FROM browser_state WHERE last_url IS NOT NULL
                UNION SELECT original_url FROM site_metadata
            """.trimIndent(), null).use { rows ->
                while (rows.moveToNext()) rememberLegacyPage(db, rows.getString(0))
            }
            context.getSharedPreferences("local_site_entries", Context.MODE_PRIVATE).all.keys.forEach {
                rememberLegacyPage(db, it)
            }
        }
    }

    private fun createLegacyPages(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE legacy_page (url TEXT PRIMARY KEY NOT NULL)")
    }

    private fun pageKey(url: String) = com.shixu.minibrowser.SiteIconSources.key(url)

    private fun rememberLegacyPage(db: SQLiteDatabase, url: String) {
        db.execSQL("INSERT OR IGNORE INTO legacy_page(url) VALUES (?)", arrayOf(pageKey(url)))
    }

    fun isLegacyPage(url: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM legacy_page WHERE url = ?", arrayOf(pageKey(url))).use { it.moveToFirst() }

    private fun createShortcutTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS website_shortcut (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                shortcut_id TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                url TEXT NOT NULL,
                icon_path TEXT,
                display_mode TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                pin_confirmed INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_shortcut_id ON website_shortcut(shortcut_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_shortcut_url ON website_shortcut(url)")
    }

    private fun createWebsiteTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS website_category (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL UNIQUE,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS saved_website (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                url TEXT NOT NULL UNIQUE,
                icon_path TEXT,
                category TEXT NOT NULL DEFAULT '未分类',
                created_at INTEGER NOT NULL,
                last_opened_at INTEGER NOT NULL DEFAULT 0,
                sort_order INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_saved_website_category ON saved_website(category)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_saved_website_sort ON saved_website(sort_order)")
        db.execSQL(
            "INSERT OR IGNORE INTO website_category(name, created_at) VALUES('未分类', ${System.currentTimeMillis()})"
        )
    }

    private fun createSiteMetadataTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS site_metadata (
                site_key TEXT PRIMARY KEY NOT NULL,
                original_url TEXT NOT NULL,
                canonical_url TEXT NOT NULL,
                start_url TEXT,
                scope TEXT,
                title TEXT,
                name TEXT,
                short_name TEXT,
                icon_url TEXT,
                icon_local_path TEXT,
                icon_source TEXT,
                icon_quality INTEGER NOT NULL DEFAULT 0,
                is_local_site INTEGER NOT NULL DEFAULT 0,
                local_root TEXT,
                local_entry TEXT,
                updated_at INTEGER NOT NULL,
                metadata_status TEXT NOT NULL DEFAULT 'partial'
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_site_metadata_updated ON site_metadata(updated_at)")
    }

    private fun createShortcutTombstoneTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS deleted_shortcut (
                shortcut_id TEXT PRIMARY KEY,
                deleted_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    fun upsertSiteMetadata(metadata: SiteMetadata) {
        val values = ContentValues().apply {
            put("site_key", metadata.siteKey)
            put("original_url", metadata.originalUrl)
            put("canonical_url", metadata.canonicalUrl)
            putNullable("start_url", metadata.startUrl)
            putNullable("scope", metadata.scope)
            putNullable("title", metadata.title)
            putNullable("name", metadata.name)
            putNullable("short_name", metadata.shortName)
            putNullable("icon_url", metadata.iconUrl)
            putNullable("icon_local_path", metadata.iconLocalPath)
            putNullable("icon_source", metadata.iconSource)
            put("icon_quality", metadata.iconQuality)
            put("is_local_site", if (metadata.isLocalSite) 1 else 0)
            putNullable("local_root", metadata.localRoot)
            putNullable("local_entry", metadata.localEntry)
            put("updated_at", metadata.updatedAt)
            put("metadata_status", metadata.metadataStatus)
        }
        writableDatabase.insertWithOnConflict("site_metadata", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getSiteMetadata(siteKey: String): SiteMetadata? {
        readableDatabase.query(
            "site_metadata",
            SITE_METADATA_COLUMNS,
            "site_key = ?",
            arrayOf(siteKey),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toSiteMetadata() else null
        }
    }

    private fun ContentValues.putNullable(key: String, value: String?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun android.database.Cursor.toSiteMetadata(): SiteMetadata = SiteMetadata(
        siteKey = getString(getColumnIndexOrThrow("site_key")),
        originalUrl = getString(getColumnIndexOrThrow("original_url")),
        canonicalUrl = getString(getColumnIndexOrThrow("canonical_url")),
        startUrl = nullableString("start_url"),
        scope = nullableString("scope"),
        title = nullableString("title"),
        name = nullableString("name"),
        shortName = nullableString("short_name"),
        iconUrl = nullableString("icon_url"),
        iconLocalPath = nullableString("icon_local_path"),
        iconSource = nullableString("icon_source"),
        iconQuality = getInt(getColumnIndexOrThrow("icon_quality")),
        isLocalSite = getInt(getColumnIndexOrThrow("is_local_site")) == 1,
        localRoot = nullableString("local_root"),
        localEntry = nullableString("local_entry"),
        updatedAt = getLong(getColumnIndexOrThrow("updated_at")),
        metadataStatus = getString(getColumnIndexOrThrow("metadata_status"))
    )

    private fun android.database.Cursor.nullableString(column: String): String? =
        getColumnIndexOrThrow(column).let { if (isNull(it)) null else getString(it) }

    fun inTransaction(action: () -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            action()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun editWebsite(site: SavedWebsite, title: String, url: String, customIcon: String? = null): Boolean {
        if (getWebsiteByUrl(url)?.let { it.id != site.id } == true) return false
        inTransaction {
            val values = ContentValues().apply { put("title", title); put("url", url) }
            if (url != site.url && isLegacyPage(site.url)) {
                writableDatabase.delete("legacy_page", "url = ?", arrayOf(pageKey(site.url)))
                rememberLegacyPage(writableDatabase, url)
            }
            if (customIcon != null) values.put("icon_path", customIcon)
            else if (url != site.url) values.putNull("icon_path")
            writableDatabase.update("saved_website", values, "id = ?", arrayOf(site.id.toString()))
            writableDatabase.update("website_shortcut", values, "url = ?", arrayOf(site.url))
        }
        return true
    }

    fun saveLastUrl(url: String, chromium: Boolean? = null) {
        val values = ContentValues().apply {
            put("last_url", url)
            if (chromium == null) putNull("last_chromium") else put("last_chromium", if (chromium) 1 else 0)
        }
        writableDatabase.update("browser_state", values, "id = 1", null)
    }

    fun lastSessionPage(): Pair<String, Boolean?>? =
        readableDatabase.rawQuery("SELECT last_url, last_chromium FROM browser_state WHERE id = 1", null).use { row ->
            if (!row.moveToFirst() || row.isNull(0) || row.getString(0).isBlank()) null
            else row.getString(0) to if (row.isNull(1)) null else (row.getInt(1) != 0)
        }

    fun getLastUrl(): String? {
        readableDatabase.query("browser_state", arrayOf("last_url"), "id = 1", null, null, null, null).use { cursor ->
            return if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
    }

    fun upsertShortcut(shortcut: WebsiteShortcut) {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.delete("deleted_shortcut", "shortcut_id = ?", arrayOf(shortcut.shortcutId))
            writableDatabase.insertWithOnConflict("website_shortcut", null, shortcut.toValues(), SQLiteDatabase.CONFLICT_REPLACE)
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    fun updateShortcutUrl(shortcutId: String, newUrl: String) {
        writableDatabase.update(
            "website_shortcut",
            ContentValues().apply { put("url", newUrl) },
            "shortcut_id = ?",
            arrayOf(shortcutId)
        )
    }

    fun markPinConfirmed(shortcutId: String) {
        writableDatabase.update(
            "website_shortcut",
            ContentValues().apply { put("pin_confirmed", 1) },
            "shortcut_id = ?",
            arrayOf(shortcutId)
        )
    }

    fun getShortcut(shortcutId: String): WebsiteShortcut? {
        readableDatabase.query("website_shortcut", SHORTCUT_COLUMNS, "shortcut_id = ?", arrayOf(shortcutId), null, null, null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toShortcut() else null
        }
    }

    fun isShortcutTombstoned(shortcutId: String): Boolean {
        readableDatabase.query(
            "deleted_shortcut",
            arrayOf("shortcut_id"),
            "shortcut_id = ?",
            arrayOf(shortcutId),
            null,
            null,
            null,
            "1"
        ).use { return it.moveToFirst() }
    }

    fun getAllShortcuts(): List<WebsiteShortcut> = readShortcuts(null)
    fun getConfirmedShortcuts(): List<WebsiteShortcut> = readShortcuts("pin_confirmed = 1")

    private fun readShortcuts(selection: String?): List<WebsiteShortcut> {
        val result = mutableListOf<WebsiteShortcut>()
        readableDatabase.query("website_shortcut", SHORTCUT_COLUMNS, selection, null, null, null, "created_at ASC").use { cursor ->
            while (cursor.moveToNext()) result += cursor.toShortcut()
        }
        return result
    }

    fun addCategory(name: String): Boolean {
        val clean = name.trim().take(24)
        if (clean.isBlank() || clean == "全部") return false
        return writableDatabase.insertWithOnConflict(
            "website_category",
            null,
            ContentValues().apply {
                put("name", clean)
                put("created_at", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_IGNORE
        ) != -1L
    }

    fun ensureCategory(name: String): String {
        val clean = name.trim().take(24).ifBlank { "未分类" }
        addCategory(clean)
        return clean
    }

    fun getCategories(): List<String> {
        val result = mutableListOf<String>()
        readableDatabase.query("website_category", arrayOf("name"), null, null, null, null, "created_at ASC").use { cursor ->
            while (cursor.moveToNext()) result += cursor.getString(0)
        }
        return result.distinct()
    }

    fun renameCategory(oldName: String, newName: String): Boolean {
        val clean = newName.trim().take(24)
        if (oldName.isBlank() || clean.isBlank() || clean == "全部") return false
        if (oldName == clean) return true
        if (getCategories().any { it == clean }) return false
        writableDatabase.beginTransaction()
        return try {
            val changed = writableDatabase.update(
                "website_category",
                ContentValues().apply { put("name", clean) },
                "name = ?",
                arrayOf(oldName)
            ) > 0
            if (changed) {
                writableDatabase.update(
                    "saved_website",
                    ContentValues().apply { put("category", clean) },
                    "category = ?",
                    arrayOf(oldName)
                )
                writableDatabase.setTransactionSuccessful()
            }
            changed
        } finally {
            writableDatabase.endTransaction()
        }
    }

    /**
     * 删除分类但不删除网页。返回网页被移动到的兜底分类；若该分类为空则返回 null。
     */
    fun deleteCategory(name: String): String? {
        val websiteCount = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM saved_website WHERE category = ?",
            arrayOf(name)
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        val others = getCategories().filter { it != name }
        var fallback: String? = null
        if (websiteCount > 0) {
            fallback = others.firstOrNull { it == "未分类" } ?: others.firstOrNull()
            if (fallback == null) {
                fallback = if (name == "未分类") "默认分类" else "未分类"
                ensureCategory(fallback)
            }
        }
        writableDatabase.beginTransaction()
        try {
            if (fallback != null) {
                writableDatabase.update(
                    "saved_website",
                    ContentValues().apply { put("category", fallback) },
                    "category = ?",
                    arrayOf(name)
                )
            }
            writableDatabase.delete("website_category", "name = ?", arrayOf(name))
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return fallback
    }

    fun upsertWebsite(website: SavedWebsite): Long {
        ensureCategory(website.category)
        val existing = getWebsiteByUrl(website.url)
        val sortOrder = when {
            website.sortOrder > 0L -> website.sortOrder
            existing != null && existing.category == website.category -> existing.sortOrder
            else -> nextSortOrder()
        }
        val values = ContentValues().apply {
            if (existing != null) put("id", existing.id)
            put("title", website.title)
            put("url", website.url)
            if (website.iconPath == null) putNull("icon_path") else put("icon_path", website.iconPath)
            put("category", website.category)
            put("created_at", website.createdAt)
            put("last_opened_at", website.lastOpenedAt)
            put("sort_order", sortOrder)
        }
        return writableDatabase.insertWithOnConflict("saved_website", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun nextSortOrder(): Long = readableDatabase.rawQuery(
        "SELECT COALESCE(MAX(sort_order), 0) + 1 FROM saved_website",
        null
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 1L }

    fun getWebsiteByUrl(url: String): SavedWebsite? {
        readableDatabase.query(
            "saved_website",
            WEBSITE_COLUMNS,
            "url = ?",
            arrayOf(url),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toWebsite() else null
        }
    }

    fun getWebsites(category: String? = null): List<SavedWebsite> {
        val result = mutableListOf<SavedWebsite>()
        val selection = if (category.isNullOrBlank() || category == "全部") null else "category = ?"
        val args = if (selection == null) null else arrayOf(category)
        readableDatabase.query(
            "saved_website",
            WEBSITE_COLUMNS,
            selection,
            args,
            null,
            null,
            "sort_order ASC, created_at ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) result += cursor.toWebsite()
        }
        return result
    }


    /**
     * Persist the user-defined drag order. Reordering inside a category only replaces
     * that category's slots in the global order so other categories stay stable.
     */
    fun reorderWebsites(category: String?, orderedIds: List<Long>) {
        if (orderedIds.size < 2) return
        val uniqueOrdered = orderedIds.distinct()
        val allIds = mutableListOf<Long>()
        readableDatabase.query(
            "saved_website",
            arrayOf("id", "category"),
            null,
            null,
            null,
            null,
            "sort_order ASC, created_at ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) allIds += cursor.getLong(0)
        }
        val finalIds = if (category.isNullOrBlank() || category == "全部") {
            val requested = uniqueOrdered.toMutableList()
            allIds.filterNot { it in requested }.forEach(requested::add)
            requested
        } else {
            val scopedSet = uniqueOrdered.toSet()
            val orderedIter = uniqueOrdered.iterator()
            allIds.map { id -> if (id in scopedSet && orderedIter.hasNext()) orderedIter.next() else id }
        }
        writableDatabase.beginTransaction()
        try {
            finalIds.forEachIndexed { index, id ->
                writableDatabase.update(
                    "saved_website",
                    ContentValues().apply { put("sort_order", (index + 1).toLong()) },
                    "id = ?",
                    arrayOf(id.toString())
                )
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    fun updateWebsiteCategory(id: Long, category: String) {
        ensureCategory(category)
        writableDatabase.update(
            "saved_website",
            ContentValues().apply { put("category", category) },
            "id = ?",
            arrayOf(id.toString())
        )
    }

    fun markWebsiteOpened(url: String) {
        writableDatabase.update(
            "saved_website",
            ContentValues().apply { put("last_opened_at", System.currentTimeMillis()) },
            "url = ?",
            arrayOf(url)
        )
    }

    /**
     * 删除网页时同步清理 MAL 内部快捷方式映射，并写入墓碑。
     * Android 启动器上的固定图标不一定允许应用强制移除，所以调用方还需要 disableShortcuts。
     */
    fun deleteWebsiteAndShortcutMappings(id: Long, url: String): List<String> {
        val shortcutIds = mutableListOf<String>()
        readableDatabase.query(
            "website_shortcut",
            arrayOf("shortcut_id"),
            "url = ?",
            arrayOf(url),
            null,
            null,
            null
        ).use { cursor -> while (cursor.moveToNext()) shortcutIds += cursor.getString(0) }

        writableDatabase.beginTransaction()
        try {
            writableDatabase.delete("legacy_page", "url = ?", arrayOf(pageKey(url)))
            writableDatabase.delete("saved_website", "id = ?", arrayOf(id.toString()))
            shortcutIds.forEach { shortcutId ->
                writableDatabase.insertWithOnConflict(
                    "deleted_shortcut",
                    null,
                    ContentValues().apply {
                        put("shortcut_id", shortcutId)
                        put("deleted_at", System.currentTimeMillis())
                    },
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            writableDatabase.delete("website_shortcut", "url = ?", arrayOf(url))
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return shortcutIds
    }

    fun deleteSiteMetadataMatching(matches: (String) -> Boolean): List<String> {
        val db = writableDatabase
        val entries = mutableListOf<Pair<String, String?>>()
        db.beginTransaction()
        try {
            db.query("site_metadata", arrayOf("site_key", "original_url", "icon_local_path"),
                null, null, null, null, null).use { rows ->
                while (rows.moveToNext()) {
                    if (matches(rows.getString(1))) entries.add(rows.getString(0) to rows.getString(2))
                }
            }
            entries.forEach { (key, _) -> db.delete("site_metadata", "site_key = ?", arrayOf(key)) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return entries.mapNotNull { it.second }
    }

    fun siteMetadataIconPaths(): Map<String, String> {
        val icons = mutableMapOf<String, String>()
        readableDatabase.query("site_metadata", arrayOf("site_key", "icon_local_path"), "icon_local_path IS NOT NULL",
            null, null, null, null).use { rows ->
            while (rows.moveToNext()) icons[rows.getString(0)] = rows.getString(1)
        }
        return icons
    }

    fun referencedSiteMetadataIcons(): Set<String> {
        val icons = mutableSetOf<String>()
        readableDatabase.query("site_metadata", arrayOf("icon_local_path"), "icon_local_path IS NOT NULL",
            null, null, null, null).use { rows ->
            while (rows.moveToNext()) icons.add(rows.getString(0))
        }
        return icons
    }

    fun deleteWebsite(id: Long) {
        writableDatabase.delete("saved_website", "id = ?", arrayOf(id.toString()))
    }

    private fun WebsiteShortcut.toValues() = ContentValues().apply {
        if (id > 0) put("id", id)
        put("shortcut_id", shortcutId)
        put("title", title)
        put("url", url)
        if (iconPath == null) putNull("icon_path") else put("icon_path", iconPath)
        put("display_mode", displayMode)
        put("created_at", createdAt)
        put("pin_confirmed", if (pinConfirmed) 1 else 0)
    }

    private fun android.database.Cursor.toShortcut(): WebsiteShortcut = WebsiteShortcut(
        id = getLong(getColumnIndexOrThrow("id")),
        shortcutId = getString(getColumnIndexOrThrow("shortcut_id")),
        title = getString(getColumnIndexOrThrow("title")),
        url = getString(getColumnIndexOrThrow("url")),
        iconPath = getColumnIndexOrThrow("icon_path").let { if (isNull(it)) null else getString(it) },
        displayMode = getString(getColumnIndexOrThrow("display_mode")),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
        pinConfirmed = getInt(getColumnIndexOrThrow("pin_confirmed")) == 1
    )

    private fun android.database.Cursor.toWebsite(): SavedWebsite = SavedWebsite(
        id = getLong(getColumnIndexOrThrow("id")),
        title = getString(getColumnIndexOrThrow("title")),
        url = getString(getColumnIndexOrThrow("url")),
        iconPath = getColumnIndexOrThrow("icon_path").let { if (isNull(it)) null else getString(it) },
        category = getString(getColumnIndexOrThrow("category")),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
        lastOpenedAt = getLong(getColumnIndexOrThrow("last_opened_at")),
        sortOrder = getLong(getColumnIndexOrThrow("sort_order"))
    )

    companion object {
        private const val DB_NAME = "browser.db"
        private const val DB_VERSION = 7
        private val SITE_METADATA_COLUMNS = arrayOf(
            "site_key", "original_url", "canonical_url", "start_url", "scope", "title", "name",
            "short_name", "icon_url", "icon_local_path", "icon_source", "icon_quality",
            "is_local_site", "local_root", "local_entry", "updated_at", "metadata_status"
        )
        private val SHORTCUT_COLUMNS = arrayOf("id", "shortcut_id", "title", "url", "icon_path", "display_mode", "created_at", "pin_confirmed")
        private val WEBSITE_COLUMNS = arrayOf("id", "title", "url", "icon_path", "category", "created_at", "last_opened_at", "sort_order")
    }
}
