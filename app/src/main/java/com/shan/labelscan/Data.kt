package com.shan.labelscan

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/** Một cuộn đã quét. Lot No là duy nhất: quét lại cùng lot sẽ báo trùng. */
@Entity(tableName = "rolls", indices = [Index(value = ["lot"], unique = true)])
data class Roll(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val item: String,        // Tên sản phẩm
    val lot: String,         // Lot No
    val thickness: Int,      // Độ dày (µm)
    val width: Int,          // Chiều rộng (mm)
    val length: Int,         // Chiều dài (m)
    val scannedAt: Long = System.currentTimeMillis(),
    val synced: Boolean = false,                      // đã đồng bộ lên Google Sheet
    @ColumnInfo(defaultValue = "''") val device: String = "",   // máy đã quét
    @ColumnInfo(defaultValue = "0") val deleted: Boolean = false // đã xoá, chờ xoá trên Sheet
)

/** Cuộn cắt (slit): cùng tên + rộng + dài + lot jumbo thì gộp thành một dòng và cộng số lượng. */
@Entity(tableName = "slits", indices = [Index(value = ["item", "width", "length", "lot"], unique = true)])
data class Slit(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val item: String,        // Tên (vd. SNJ-ASRW4-08A)
    val width: Int,          // Chiều rộng (mm)
    val length: Int,         // Chiều dài (m)
    val lot: String,         // BF/LOT hoặc JUMBO NO, đúng như in trên tem
    val qty: Int = 1,        // Số lượng cuộn
    @ColumnInfo(defaultValue = "0") val thickness: Int = 0,   // Độ dày (µm), 0 = chưa nhập
    val scannedAt: Long = System.currentTimeMillis(),
    val synced: Boolean = false,
    val device: String = "",
    val deleted: Boolean = false
)

fun slitKey(item: String, width: Int, length: Int, lot: String) = "$item|$width|$length|$lot"

/** Một dòng trong danh sách nhập hàng (từ tab "Imports" của Google Sheet). */
@Entity(tableName = "imports")
data class Import(
    @PrimaryKey val key: String,   // Lot đã chuẩn hoá (chữ HOA, bỏ ký tự lạ) để tra cứu
    val lot: String,
    val date: String,              // yyyy-MM-dd
    val maker: String,             // Nhà sản xuất
    val dest: String               // Đích đến
)

fun normLot(s: String): String = s.uppercase().filter { it.isLetterOrDigit() }

/** Tra lot trong danh sách nhập hàng: khớp đúng, hoặc một bên là phần đầu của bên kia (>= 10 ký tự). */
fun lookupImport(map: Map<String, Import>, lot: String): Import? {
    val k = normLot(lot)
    if (k.length < 6) return null
    map[k]?.let { return it }
    if (k.length >= 10) {
        return map.values.firstOrNull { it.key.length >= 10 && (it.key.startsWith(k) || k.startsWith(it.key)) }
    }
    return null
}

/** yyyy-MM-dd -> dd/MM/yyyy */
fun showDate(d: String): String {
    val p = d.split("-")
    return if (p.size == 3) "${p[2]}/${p[1]}/${p[0]}" else d
}

@Dao
interface RollDao {
    /** Thêm mới hoặc thay bản cũ cùng Lot No. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(r: Roll): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(r: Roll): Long

    @Update
    suspend fun update(r: Roll)

    @Query("SELECT * FROM rolls WHERE deleted = 0 ORDER BY scannedAt DESC")
    fun all(): Flow<List<Roll>>

    @Query("SELECT * FROM rolls")
    suspend fun everything(): List<Roll>

    @Query("SELECT * FROM rolls WHERE synced = 0")
    suspend fun unsynced(): List<Roll>

    @Query("UPDATE rolls SET synced = 1 WHERE id IN (:ids)")
    suspend fun markSynced(ids: List<Long>)

    @Query("DELETE FROM rolls WHERE id IN (:ids)")
    suspend fun deleteIds(ids: List<Long>)

    @Query("UPDATE rolls SET deleted = 1, synced = 0 WHERE id = :id")
    suspend fun markDeleted(id: Long)

    @Query("SELECT * FROM imports")
    fun imports(): Flow<List<Import>>

    @Query("DELETE FROM imports")
    suspend fun clearImports()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertImports(list: List<Import>)

    // ---- Cuộn cắt (slit) ----
    @Query("SELECT * FROM slits WHERE deleted = 0 ORDER BY scannedAt DESC")
    fun slits(): Flow<List<Slit>>

    @Query("SELECT * FROM slits")
    suspend fun everythingSlits(): List<Slit>

    @Query("SELECT * FROM slits WHERE synced = 0")
    suspend fun unsyncedSlits(): List<Slit>

    @Query("SELECT * FROM slits WHERE item = :item AND width = :width AND length = :length AND lot = :lot LIMIT 1")
    suspend fun findSlit(item: String, width: Int, length: Int, lot: String): Slit?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSlit(s: Slit): Long

    @Update
    suspend fun updateSlit(s: Slit)

    @Query("UPDATE slits SET synced = 1 WHERE id IN (:ids)")
    suspend fun markSlitsSynced(ids: List<Long>)

    @Query("DELETE FROM slits WHERE id IN (:ids)")
    suspend fun deleteSlitIds(ids: List<Long>)

    @Query("UPDATE slits SET deleted = 1, synced = 0 WHERE id = :id")
    suspend fun markSlitDeleted(id: Long)

    @Query("UPDATE slits SET synced = 0 WHERE deleted = 0")
    suspend fun unsyncAllSlits()

    /** Đổi sang Sheet khác -> đẩy lại toàn bộ. */
    @Query("UPDATE rolls SET synced = 0 WHERE deleted = 0")
    suspend fun unsyncAll()
}

private val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE rolls ADD COLUMN device TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE rolls ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0")
    }
}

private val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `imports` (`key` TEXT NOT NULL, `lot` TEXT NOT NULL, " +
                "`date` TEXT NOT NULL, `maker` TEXT NOT NULL, `dest` TEXT NOT NULL, PRIMARY KEY(`key`))"
        )
    }
}

private val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `slits` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`item` TEXT NOT NULL, `width` INTEGER NOT NULL, `length` INTEGER NOT NULL, `lot` TEXT NOT NULL, " +
                "`qty` INTEGER NOT NULL, `scannedAt` INTEGER NOT NULL, `synced` INTEGER NOT NULL, " +
                "`device` TEXT NOT NULL, `deleted` INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_slits_item_width_length_lot` " +
                "ON `slits` (`item`, `width`, `length`, `lot`)"
        )
    }
}

private val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE slits ADD COLUMN thickness INTEGER NOT NULL DEFAULT 0")
    }
}

@Database(entities = [Roll::class, Import::class, Slit::class], version = 5, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): RollDao

    companion object {
        @Volatile private var inst: AppDb? = null
        fun get(c: Context): AppDb = inst ?: synchronized(this) {
            inst ?: Room.databaseBuilder(c.applicationContext, AppDb::class.java, "labelscan.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                .build().also { inst = it }
        }
    }
}
