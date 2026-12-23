package me.timschneeberger.rootlessjamesdsp.model.room

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.CoroutineScope

@Database(entities = [BlockedApp::class, AllowedApp::class], version = 2)
abstract class AppBlocklistDatabase : RoomDatabase() {
    abstract fun appBlocklistDao(): AppBlocklistDao

    private class AppBlocklistDatabaseCallback(
        private val scope: CoroutineScope
    ) : Callback()

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `allowed_apps` (" +
                        "`uid` INTEGER NOT NULL, " +
                        "`package_name` TEXT, " +
                        "`app_name` TEXT, " +
                        "PRIMARY KEY(`uid`))"
                )
            }
        }

        // Singleton prevents multiple instances of database opening at the
        // same time.
        @Volatile
        private var INSTANCE: AppBlocklistDatabase? = null

        fun getDatabase(context: Context, scope: CoroutineScope): AppBlocklistDatabase {
            // if the INSTANCE is not null, then return it,
            // if it is, then create the database
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                        context.applicationContext,
                        AppBlocklistDatabase::class.java,
                        "blocked_apps.db"
                    )
                    .addMigrations(MIGRATION_1_2)
                    .addCallback(AppBlocklistDatabaseCallback(scope))
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
