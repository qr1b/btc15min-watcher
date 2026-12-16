package app.paper15.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import app.paper15.core.CC_PER_MILLI
import app.paper15.core.Cc
import app.paper15.core.Side
import kotlinx.coroutines.flow.Flow

/** Lifecycle of one paper entry. */
object TradeStatus {
    const val OPEN = "OPEN"
    const val SOLD = "SOLD"
    const val SETTLED = "SETTLED"
    /** Settled from the Coinbase proxy; reconciled when Kalshi publishes `result`. */
    const val PROVISIONAL = "PROVISIONAL"
}

/** One paper entry (lot). Every buy creates a row; selling or settlement closes it. */
@Entity(tableName = "trades", indices = [Index("ticker"), Index("status")])
data class TradeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ticker: String,
    val closeTs: Long,
    val strike: Double,
    val side: String,
    val contracts: Int,
    val entryPrice: Int,
    val entryFeeCc: Long,
    val entryTs: Long,
    val auto: Boolean,
    val status: String = TradeStatus.OPEN,
    val exitPrice: Int? = null,
    val exitFeeCc: Long = 0,
    val exitTs: Long? = null,
    val exitReason: String? = null,
    val pnlCc: Long? = null,
    /** "yes"/"no" for settled rows. */
    val result: String? = null,
    /** A real-money lot on Kalshi (false: the paper account). */
    @ColumnInfo(defaultValue = "0") val live: Boolean = false,
    /**
     * Exact cost for live lots, whose fills can be at several prices: then
     * [entryPrice] is only the rounded average. Null for paper lots.
     */
    val costOverrideCc: Long? = null,
    /** Kalshi order id of the buy, for live lots. */
    val orderId: String? = null,
) {
    val sideEnum: Side get() = Side.valueOf(side)
    val costCc: Cc get() = costOverrideCc ?: (contracts.toLong() * entryPrice * CC_PER_MILLI + entryFeeCc)
    val isOpen: Boolean get() = status == TradeStatus.OPEN
}

@Dao
interface TradeDao {
    @Query("SELECT * FROM trades ORDER BY entryTs DESC, id DESC")
    fun observeAll(): Flow<List<TradeEntity>>

    @Query("SELECT * FROM trades")
    suspend fun all(): List<TradeEntity>

    @Query("SELECT * FROM trades WHERE status = 'OPEN'")
    suspend fun open(): List<TradeEntity>

    @Query("SELECT * FROM trades WHERE ticker = :ticker")
    suspend fun forTicker(ticker: String): List<TradeEntity>

    @Query("SELECT * FROM trades WHERE status IN ('OPEN','PROVISIONAL') AND closeTs <= :now")
    suspend fun awaitingSettlement(now: Long): List<TradeEntity>

    @Insert
    suspend fun insert(t: TradeEntity): Long

    @Update
    suspend fun update(ts: List<TradeEntity>)

    @Query("DELETE FROM trades")
    suspend fun clear()

    @Query("DELETE FROM trades WHERE live = 0")
    suspend fun clearPaper()
}

// ---- Backtest cache ----

@Entity(tableName = "hist_markets", indices = [Index("closeTs")])
data class HistMarketEntity(
    @PrimaryKey val ticker: String,
    val openTs: Long,
    val closeTs: Long,
    val strike: Double,
    val result: String,
    val barsLoaded: Boolean,
)

@Entity(tableName = "kalshi_bars", primaryKeys = ["ticker", "endTs"])
data class KalshiBarEntity(val ticker: String, val endTs: Long, val yesBid: Int?, val yesAsk: Int?)

@Entity(tableName = "btc_minutes")
data class BtcMinuteEntity(@PrimaryKey val endTs: Long, val close: Double)

@Entity(tableName = "meta")
data class MetaEntity(@PrimaryKey val key: String, val value: Long)

@Dao
interface CacheDao {
    @Query("SELECT * FROM hist_markets WHERE closeTs BETWEEN :from AND :to ORDER BY closeTs")
    suspend fun markets(from: Long, to: Long): List<HistMarketEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMarkets(ms: List<HistMarketEntity>)

    @Query("UPDATE hist_markets SET barsLoaded = 1 WHERE ticker = :ticker")
    suspend fun markBarsLoaded(ticker: String)

    @Query("SELECT * FROM kalshi_bars WHERE ticker = :ticker ORDER BY endTs")
    suspend fun bars(ticker: String): List<KalshiBarEntity>

    @Query("SELECT * FROM kalshi_bars WHERE ticker IN (:tickers) ORDER BY ticker, endTs")
    suspend fun barsFor(tickers: List<String>): List<KalshiBarEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putBars(bs: List<KalshiBarEntity>)

    @Query("SELECT * FROM btc_minutes WHERE endTs BETWEEN :from AND :to")
    suspend fun btc(from: Long, to: Long): List<BtcMinuteEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putBtc(bs: List<BtcMinuteEntity>)

    @Query("SELECT value FROM meta WHERE `key` = :key")
    suspend fun meta(key: String): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMeta(m: MetaEntity)

    @Query("SELECT COUNT(*) FROM hist_markets")
    suspend fun marketCount(): Int

    @Query("DELETE FROM hist_markets")
    suspend fun clearMarkets()

    @Query("DELETE FROM kalshi_bars")
    suspend fun clearBars()

    @Query("DELETE FROM btc_minutes")
    suspend fun clearBtc()

    @Query("DELETE FROM meta")
    suspend fun clearMeta()
}

@Database(
    entities = [TradeEntity::class, HistMarketEntity::class, KalshiBarEntity::class, BtcMinuteEntity::class, MetaEntity::class],
    version = 2,
    exportSchema = true,
)
abstract class AppDb : RoomDatabase() {
    abstract fun trades(): TradeDao
    abstract fun cache(): CacheDao

    companion object {
        fun create(ctx: Context): AppDb = Room.databaseBuilder(ctx, AppDb::class.java, "paper15.db").addMigrations(M1_2).build()

        /** Adds the live-trading columns; every existing row is a paper lot. */
        val M1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE trades ADD COLUMN live INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE trades ADD COLUMN costOverrideCc INTEGER")
                db.execSQL("ALTER TABLE trades ADD COLUMN orderId TEXT")
            }
        }
    }
}
