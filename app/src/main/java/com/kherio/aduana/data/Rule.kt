package com.kherio.aduana.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/**
 * One firewall rule. All match fields are optional; a null field means "any".
 *
 * proto:  ANY | TCP | UDP
 * iface:  ANY | WIFI | MOBILE
 * action: BLOCK | ALLOW  (ALLOW rules are evaluated before BLOCK rules)
 * domain: optional host name (matches the name and its sub-domains); resolved to IPs when applied
 * screenOffOnly: the rule is only active while the screen is off
 */
@Entity(tableName = "rules")
data class Rule(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val pkg: String? = null,
    val proto: String = "ANY",
    val ip: String? = null,
    val port: String? = null,
    val iface: String = "ANY",
    val action: String = "BLOCK",
    val enabled: Boolean = true,
    val note: String = "",
    val domain: String? = null,
    val screenOffOnly: Boolean = false,
    /** Epoch millis after which the rule no longer applies (null = permanent). */
    val expiresAt: Long? = null
)

/** "Block this app on this interface" rule created by the Apps tab switches. */
fun isAppRule(r: Rule, pkg: String, iface: String): Boolean =
    r.pkg == pkg && r.ip == null && r.port == null && r.domain == null && !r.screenOffOnly &&
        r.proto == "ANY" && r.iface == iface && r.action == "BLOCK"

/** "Allow this app" entry of the strict (whitelist) mode, created by the Apps tab. */
fun isWhitelistRule(r: Rule, pkg: String): Boolean =
    r.pkg == pkg && r.ip == null && r.port == null && r.domain == null && !r.screenOffOnly &&
        r.proto == "ANY" && r.iface == "ANY" && r.action == "ALLOW"

/** One row of the persistent connection history. */
@Entity(tableName = "log", indices = [Index("time"), Index("ip")])
data class LogRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val time: Long,
    val label: String,
    val pkg: String?,
    val proto: String,
    val ip: String,
    val port: Int,
    val host: String?
)

/** IP -> host name learned from SNI / DNS captures (kept so domain rules survive restarts). */
@Entity(tableName = "hosts")
data class HostRow(
    @PrimaryKey val ip: String,
    val host: String,
    val time: Long
)

@Dao
interface RuleDao {
    @Query("SELECT * FROM rules ORDER BY id")
    fun all(): Flow<List<Rule>>

    @Query("SELECT * FROM rules ORDER BY id")
    suspend fun allOnce(): List<Rule>

    @Insert
    suspend fun insert(rule: Rule): Long

    @Update
    suspend fun update(rule: Rule)

    @Delete
    suspend fun delete(rule: Rule)
}

@Dao
interface LogDao {
    @Insert
    suspend fun insert(row: LogRow)

    /** [q] is matched (LIKE) against app name, package, host and IP. */
    @Query(
        "SELECT * FROM log WHERE time >= :from AND time < :to AND " +
            "(label LIKE '%' || :q || '%' OR pkg LIKE '%' || :q || '%' OR " +
            "host LIKE '%' || :q || '%' OR ip LIKE '%' || :q || '%') " +
            "ORDER BY time DESC LIMIT :limit"
    )
    suspend fun search(q: String, from: Long, to: Long, limit: Int): List<LogRow>

    @Query("SELECT COUNT(*) FROM log")
    suspend fun count(): Int

    @Query("DELETE FROM log WHERE time < :before")
    suspend fun prune(before: Long)

    @Query("DELETE FROM log")
    suspend fun clear()

    /** Fills in the host of recent rows once the SNI / DNS event for their IP arrives. */
    @Query("UPDATE log SET host = :host WHERE ip = :ip AND host IS NULL AND time >= :since")
    suspend fun fillHost(ip: String, host: String, since: Long)
}

@Dao
interface HostDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: HostRow)

    @Query("SELECT * FROM hosts ORDER BY time DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<HostRow>

    @Query("DELETE FROM hosts WHERE time < :before")
    suspend fun prune(before: Long)
}

@Database(
    entities = [Rule::class, LogRow::class, HostRow::class],
    version = 3,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun rules(): RuleDao
    abstract fun log(): LogDao
    abstract fun hosts(): HostDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE rules ADD COLUMN domain TEXT")
                db.execSQL("ALTER TABLE rules ADD COLUMN screenOffOnly INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS log (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "time INTEGER NOT NULL, label TEXT NOT NULL, pkg TEXT, proto TEXT NOT NULL, " +
                        "ip TEXT NOT NULL, port INTEGER NOT NULL, host TEXT)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_log_time ON log (time)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_log_ip ON log (ip)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS hosts (ip TEXT PRIMARY KEY NOT NULL, " +
                        "host TEXT NOT NULL, time INTEGER NOT NULL)"
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE rules ADD COLUMN expiresAt INTEGER")
            }
        }

        fun get(ctx: Context): AppDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                ctx.applicationContext, AppDatabase::class.java, "aduana.db"
            ).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build().also { instance = it }
        }
    }
}
