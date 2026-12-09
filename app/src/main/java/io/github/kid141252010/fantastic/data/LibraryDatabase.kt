package io.github.kid141252010.fantastic.data

import android.content.Context
import java.io.File
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

/** Versioned JSON documents keep the existing domain codecs while Room owns durable transactions. */
@Entity(tableName = "library_documents")
internal data class LibraryDocument(
    @PrimaryKey val id: String,
    val payload: String,
    val updatedAtMs: Long,
)

@Dao
internal interface LibraryDocumentDao {
    @Query("SELECT * FROM library_documents WHERE id = :id LIMIT 1")
    suspend fun get(id: String): LibraryDocument?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(document: LibraryDocument)
}

@Database(entities = [LibraryDocument::class], version = 1, exportSchema = false)
internal abstract class LibraryDatabase : RoomDatabase() {
    abstract fun documents(): LibraryDocumentDao

    companion object {
        private const val DATABASE_NAME = "fantastic-library.db"

        @Volatile private var instance: LibraryDatabase? = null

        fun get(context: Context): LibraryDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                LibraryDatabase::class.java,
                File(context.applicationContext.noBackupFilesDir, DATABASE_NAME).absolutePath,
            ).build().also { instance = it }
        }
    }
}

internal const val LOCAL_LIBRARY_DOCUMENT = "local-library-v1"
internal const val ONLINE_LIBRARY_DOCUMENT = "online-library-v1"
