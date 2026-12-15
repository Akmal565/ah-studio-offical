package com.example.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * XC-03 regression tests: the Room database must migrate user data forward, never destroy it.
 *
 * These tests build REAL version-1 / version-2 SQLite fixture files (the schemas that shipped
 * before exportSchema was enabled), then open them through the production
 * [AppDatabase.getDatabase]-equivalent builder with the production migrations and verify every
 * user row survives with correct migrated defaults.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DatabaseMigrationTest {

  private lateinit var context: Context
  private lateinit var dbPath: String

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    context.deleteDatabase("migration_test.db")
    dbPath = context.getDatabasePath("migration_test.db").absolutePath
  }

  @After
  fun tearDown() {
    context.deleteDatabase("migration_test.db")
  }

  /** Creates a version-1 fixture: the projects + exported_videos tables WITHOUT the four columns
   *  added in 1->2, and no crash_recovery / user_accounts / oauth_connections tables. Room
   *  validates the WHOLE migrated schema against the current entities, so every pre-v1 table
   *  (exported_videos) must exist here with its unchanged columns. */
  private fun createV1Fixture(projectName: String, timelineJson: String) {
    val db = SQLiteDatabase.openOrCreateDatabase(dbPath, null)
    db.use {
      it.execSQL(
        """
        CREATE TABLE IF NOT EXISTS projects (
          id TEXT NOT NULL PRIMARY KEY,
          name TEXT NOT NULL,
          durationMs INTEGER NOT NULL,
          lastEditedTime INTEGER NOT NULL,
          thumbnailPath TEXT NOT NULL,
          aspectRatio TEXT NOT NULL,
          resolution TEXT NOT NULL,
          fps INTEGER NOT NULL,
          timelineJson TEXT NOT NULL,
          isDraft INTEGER NOT NULL
        )
        """.trimIndent()
      )
      it.execSQL(
        """
        CREATE TABLE IF NOT EXISTS exported_videos (
          id TEXT NOT NULL PRIMARY KEY,
          projectId TEXT NOT NULL,
          title TEXT NOT NULL,
          filePath TEXT NOT NULL,
          durationMs INTEGER NOT NULL,
          resolution TEXT NOT NULL,
          fps INTEGER NOT NULL,
          timestamp INTEGER NOT NULL,
          fileSizeBytes INTEGER NOT NULL
        )
        """.trimIndent()
      )
      it.execSQL(
        """
        INSERT INTO exported_videos (id, projectId, title, filePath, durationMs, resolution, fps, timestamp, fileSizeBytes)
        VALUES ('exp-1', 'proj-v1', 'Old Export', '/tmp/old.mp4', 15000, '1080p', 30, 1700000000000, 1048576)
        """.trimIndent()
      )
      it.execSQL(
        """
        INSERT INTO projects (id, name, durationMs, lastEditedTime, thumbnailPath, aspectRatio,
          resolution, fps, timelineJson, isDraft)
        VALUES ('proj-v1', '$projectName', 15000, 1700000000000, '', '9:16', '1080p', 30,
          '${timelineJson.replace("'", "''")}', 0)
        """.trimIndent()
      )
      it.version = 1
    }
  }

  /** Creates a version-2 fixture: projects + exported_videos WITH the 1->2 columns + crash_recovery
   *  table, but no user_accounts / oauth_connections. */
  private fun createV2Fixture() {
    val db = SQLiteDatabase.openOrCreateDatabase(dbPath, null)
    db.use {
      it.execSQL(
        """
        CREATE TABLE IF NOT EXISTS projects (
          id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, durationMs INTEGER NOT NULL,
          lastEditedTime INTEGER NOT NULL, thumbnailPath TEXT NOT NULL, aspectRatio TEXT NOT NULL,
          resolution TEXT NOT NULL, fps INTEGER NOT NULL, timelineJson TEXT NOT NULL,
          isDraft INTEGER NOT NULL, sampleRate INTEGER NOT NULL DEFAULT 48000,
          canvasColor INTEGER NOT NULL DEFAULT -16777216,
          hasMissingMedia INTEGER NOT NULL DEFAULT 0,
          extraMetadataJson TEXT NOT NULL DEFAULT '{}'
        )
        """.trimIndent()
      )
      it.execSQL(
        """
        CREATE TABLE IF NOT EXISTS exported_videos (
          id TEXT NOT NULL PRIMARY KEY,
          projectId TEXT NOT NULL,
          title TEXT NOT NULL,
          filePath TEXT NOT NULL,
          durationMs INTEGER NOT NULL,
          resolution TEXT NOT NULL,
          fps INTEGER NOT NULL,
          timestamp INTEGER NOT NULL,
          fileSizeBytes INTEGER NOT NULL
        )
        """.trimIndent()
      )
      it.execSQL(
        """
        CREATE TABLE IF NOT EXISTS crash_recovery (
          id TEXT NOT NULL PRIMARY KEY, projectId TEXT NOT NULL, projectName TEXT NOT NULL,
          timestamp INTEGER NOT NULL, timelineJson TEXT NOT NULL, settingsJson TEXT NOT NULL,
          isDirty INTEGER NOT NULL DEFAULT 1
        )
        """.trimIndent()
      )
      it.execSQL(
        """
        INSERT INTO projects (id, name, durationMs, lastEditedTime, thumbnailPath, aspectRatio,
          resolution, fps, timelineJson, isDraft)
        VALUES ('proj-v2', 'V2 Project', 45000, 1700000001000, '', '16:9', '1080p', 24,
          '{"v":2}', 0)
        """.trimIndent()
      )
      it.execSQL(
        """
        INSERT INTO crash_recovery (id, projectId, projectName, timestamp, timelineJson, settingsJson, isDirty)
        VALUES ('active_session', 'proj-v2', 'V2 Project', 1700000002000, '{"v":2}', '{}', 1)
        """.trimIndent()
      )
      it.version = 2
    }
  }

  @Test
  fun migration1To3_preservesProjectAndAddsDefaults() = runBlocking {
    createV1Fixture(projectName = "Holiday Edit", timelineJson = "{\"v\":1,\"clips\":3}")
    val db = Room.databaseBuilder(context, AppDatabase::class.java, "migration_test.db")
      .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3)
      .allowMainThreadQueries()
      .build()
    try {
      val project = db.projectDao().getProjectById("proj-v1")
      assertNotNull("Project row must survive the 1->3 migration", project)
      assertEquals("Holiday Edit", project!!.name)
      assertEquals("{\"v\":1,\"clips\":3}", project.timelineJson)
      assertEquals(15000L, project.durationMs)
      // Migrated columns get their safe defaults (canvasColor default is the Int bits -16777216,
      // matching the MIGRATION_1_2 DDL and the entity's stored value for opaque black).
      assertEquals(48000, project.sampleRate)
      assertEquals(-16777216L, project.canvasColor)
      assertFalse(project.hasMissingMedia)
      assertEquals("{}", project.extraMetadataJson)
      // Pre-v1 export records survive untouched.
      val exports = db.exportedVideoDao().getAllExportedVideos().first()
      assertEquals(1, exports.size)
      assertEquals("Old Export", exports.first().title)
      // 1->2 also creates the crash-recovery table: it must be usable right away.
      db.crashRecoveryDao().saveSession(
        CrashRecoveryEntity(projectId = "proj-v1", projectName = "Holiday Edit", timestamp = 1L, timelineJson = "{}")
      )
      assertNotNull(db.crashRecoveryDao().getActiveSession())
    } finally {
      db.close()
    }
  }

  @Test
  fun migration2To3_preservesProjectsAndCrashRecovery() = runBlocking {
    createV2Fixture()
    val db = Room.databaseBuilder(context, AppDatabase::class.java, "migration_test.db")
      .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3)
      .allowMainThreadQueries()
      .build()
    try {
      val project = db.projectDao().getProjectById("proj-v2")
      assertNotNull("Project row must survive the 2->3 migration", project)
      assertEquals("V2 Project", project!!.name)
      assertEquals(45000L, project.durationMs)
      val session = db.crashRecoveryDao().getActiveSession()
      assertNotNull("Crash-recovery snapshot must survive the 2->3 migration", session)
      assertEquals("proj-v2", session!!.projectId)
      // 2->3 creates the account tables.
      val accounts = db.accountDao().getAllAccounts().first()
      assertTrue(accounts.isEmpty())
    } finally {
      db.close()
    }
  }

  @Test
  fun noDestructiveFallback_unknownFutureVersion_failsLoudlyNotWipes() {
    createV1Fixture(projectName = "Keep Me", timelineJson = "{}")
    // A database from a HIGHER, unknown schema version must fail loudly (Room throws) rather
    // than being silently deleted by a destructive fallback. Room only validates on first real
    // access, so the test must run a query, not merely build the database.
    val raw = SQLiteDatabase.openDatabase(dbPath, null, 0)
    raw.version = 99
    raw.close()
    val threw = try {
      val db = Room.databaseBuilder(context, AppDatabase::class.java, "migration_test.db")
        .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3)
        .allowMainThreadQueries()
        .build()
      kotlinx.coroutines.runBlocking { db.projectDao().getProjectById("proj-v1") }
      false
    } catch (t: Throwable) {
      true
    }
    assertTrue("Unknown future schema must fail loudly, not wipe data", threw)
    // The database FILE itself must still exist untouched (not deleted by the builder).
    assertTrue(SQLiteDatabase.openDatabase(dbPath, null, 0).version == 99)
  }
}
