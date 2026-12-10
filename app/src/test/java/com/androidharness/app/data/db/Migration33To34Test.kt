package com.androidharness.app.data.db

import java.sql.Connection
import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The 33 to 34 upgrade: a project can carry the description it was created with.
 *
 * Run over a real SQLite file with projects in it, because that is what an install has:
 * the column must appear, every existing project must keep its name, workspaces and chats,
 * and every one of them must read as "no description" rather than an empty one.
 */
class Migration33To34Test {

    private fun open(): Connection = DriverManager.getConnection("jdbc:sqlite::memory:").apply { autoCommit = true }

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.int(sql: String): Int =
        createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getInt(1) } }

    // `run {}` keeps the `use {}` result as the return value instead of being read as a block.
    private fun Connection.string(sql: String): String? = run {
        createStatement().use { st -> st.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null } }
    }

    /** The project table exactly as version 33 left it. */
    private fun Connection.create33() = exec(
        "CREATE TABLE work_projects (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, " +
            "selectionJson TEXT NOT NULL, createdAt INTEGER NOT NULL, chatNamePattern TEXT)",
    )

    @Test
    fun `existing projects keep their data and have no description`() {
        val db = open()
        db.create33()
        db.exec("INSERT INTO work_projects VALUES ('p1','Alpha','{\"grants\":[]}',100,'ALPHA #')")
        db.exec("INSERT INTO work_projects VALUES ('p2','Beta','{\"grants\":[]}',200,NULL)")

        AppDatabase.MIGRATION_33_34_SQL.forEach { db.exec(it) }

        assertEquals("rows preserved", 2, db.int("SELECT COUNT(*) FROM work_projects"))
        assertEquals("name preserved", "Alpha", db.string("SELECT name FROM work_projects WHERE id='p1'"))
        assertEquals("pattern preserved", "ALPHA #", db.string("SELECT chatNamePattern FROM work_projects WHERE id='p1'"))
        // Both rows above carry the same selection, so a preserved selection matches both.
        assertEquals("selection preserved", 2, db.int("SELECT COUNT(*) FROM work_projects WHERE selectionJson = '{\"grants\":[]}'"))
        assertEquals("selection text intact", 1, db.int("SELECT COUNT(*) FROM work_projects WHERE id='p1' AND selectionJson = '{\"grants\":[]}'"))
        assertNull("old projects have no description", db.string("SELECT description FROM work_projects WHERE id='p1'"))
    }

    @Test
    fun `the new column is present and written`() {
        val db = open()
        db.create33()
        AppDatabase.MIGRATION_33_34_SQL.forEach { db.exec(it) }
        assertEquals(1, db.int("SELECT COUNT(*) FROM pragma_table_info('work_projects') WHERE name='description'"))
        db.exec("INSERT INTO work_projects (id,name,selectionJson,createdAt,description) VALUES ('p3','Gamma','{}',1,'Ship the release')")
        assertEquals("Ship the release", db.string("SELECT description FROM work_projects WHERE id='p3'"))
    }

    @Test
    fun `migrating an empty table is harmless`() {
        val db = open()
        db.create33()
        AppDatabase.MIGRATION_33_34_SQL.forEach { db.exec(it) }
        assertEquals(0, db.int("SELECT COUNT(*) FROM work_projects"))
    }
}
