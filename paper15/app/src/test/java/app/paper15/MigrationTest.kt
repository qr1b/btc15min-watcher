package app.paper15

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.paper15.data.AppDb
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** A database written by the previous version opens, keeps its trades, and reads them as paper. */
@RunWith(RobolectricTestRunner::class)
class MigrationTest {
    @Test fun `version 1 upgrades to 2 with every trade on paper`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val schema = Json.parseToJsonElement(File("schemas/app.paper15.data.AppDb/1.json").readText()).jsonObject["database"]!!.jsonObject
        val file = ctx.getDatabasePath("migrate.db").apply { parentFile?.mkdirs(); delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            for (e in schema["entities"]!!.jsonArray) {
                val o = e.jsonObject
                db.execSQL(o["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", o["tableName"]!!.jsonPrimitive.content))
                o["indices"]?.jsonArray?.forEach { i ->
                    db.execSQL(i.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", o["tableName"]!!.jsonPrimitive.content))
                }
            }
            schema["setupQueries"]!!.jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
            db.execSQL(
                "INSERT INTO trades (ticker, closeTs, strike, side, contracts, entryPrice, entryFeeCc, entryTs, auto, status, exitFeeCc) " +
                    "VALUES ('KXBTC15M-OLD', 100, 1.0, 'UP', 5, 870, 40, 50, 1, 'OPEN', 0)",
            )
            db.version = 1
        }
        val room = Room.databaseBuilder(ctx, AppDb::class.java, "migrate.db").addMigrations(AppDb.M1_2).allowMainThreadQueries().build()
        val t = room.trades().all().single()
        assertEquals("KXBTC15M-OLD", t.ticker)
        assertFalse(t.live)
        assertEquals(5L * 870 * 10 + 40, t.costCc)
        room.close()
    }
}
