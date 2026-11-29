package com.kherio.aduana.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * One firewall rule. All match fields are optional; a null field means "any".
 *
 * proto:  ANY | TCP | UDP
 * iface:  ANY | WIFI | MOBILE
 * action: BLOCK | ALLOW  (ALLOW rules are evaluated before BLOCK rules)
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
    /** Domain (and its subdomains) to match instead of [ip]; resolved to IPs when applying. */
    val domain: String? = null,
    /** Epoch millis after which the rule no longer applies (null = permanent). */
    val expiresAt: Long? = null
)

/** "Block this app on this interface" rule created by the Apps tab switches. */
fun isAppRule(r: Rule, pkg: String, iface: String): Boolean =
    r.pkg == pkg && r.ip == null && r.port == null &&
        r.proto == "ANY" && r.iface == iface && r.action == "BLOCK"

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE rules ADD COLUMN domain TEXT")
        db.execSQL("ALTER TABLE rules ADD COLUMN expiresAt INTEGER")
    }
}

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

@Database(entities = [Rule::class], version = 2, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun rules(): RuleDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        fun get(ctx: Context): AppDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                ctx.applicationContext, AppDatabase::class.java, "aduana.db"
            ).addMigrations(MIGRATION_1_2).build().also { instance = it }
        }
    }
}
