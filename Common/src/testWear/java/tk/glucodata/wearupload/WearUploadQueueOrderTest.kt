package tk.glucodata.wearupload

import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class WearUploadQueueOrderTest {
    @Test
    fun newestFirstAfterOutageThenOldestBacklogAndNewArrivalsPreemptBacklog() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { statement ->
                statement.execute("CREATE TABLE queue (session TEXT NOT NULL, identifier TEXT NOT NULL, sample_ms INTEGER NOT NULL, payload TEXT NOT NULL)")
                statement.execute("CREATE TABLE delivery (session TEXT PRIMARY KEY, code INTEGER NOT NULL, sent_ms INTEGER NOT NULL)")
                statement.execute("INSERT INTO queue VALUES ('a','old',100,'{}'),('a','new',290,'{}'),('a','recent',260,'{}'),('a','older',200,'{}'),('b','different',300,'{}')")
                statement.execute("INSERT INTO delivery VALUES ('b',200,999)")
            }
            fun nextAndAcknowledge(id: String) {
                val sampleMs = db.prepareStatement(WearUploadQueueOrder.NEXT_POINT_SQL).use { stmt ->
                    stmt.setString(1, "a")
                    stmt.executeQuery().use { rs ->
                        check(rs.next())
                        assertEquals(id, rs.getString(1))
                        rs.getLong(2)
                    }
                }
                db.prepareStatement("INSERT INTO delivery VALUES ('a',200,?) ON CONFLICT(session) DO UPDATE SET sent_ms=max(sent_ms,excluded.sent_ms)").use { stmt ->
                    stmt.setLong(1, sampleMs)
                    stmt.executeUpdate()
                }
                db.prepareStatement("DELETE FROM queue WHERE session=? AND identifier=?").use { stmt ->
                    stmt.setString(1, "a")
                    stmt.setString(2, id)
                    stmt.executeUpdate()
                }
            }
            nextAndAcknowledge("new")
            nextAndAcknowledge("old")
            db.createStatement().use { it.execute("INSERT INTO queue VALUES ('a','new-live',310,'{}')") }
            nextAndAcknowledge("new-live")
            nextAndAcknowledge("older")
            nextAndAcknowledge("recent")
            db.prepareStatement(WearUploadQueueOrder.NEXT_POINT_SQL).use { stmt ->
                stmt.setString(1, "a")
                stmt.executeQuery().use { rs -> assertFalse(rs.next()) }
            }
        }
    }
}
