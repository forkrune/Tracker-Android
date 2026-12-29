package com.adsamcik.tracker.shared.base.database.legacy

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.core.content.edit
import com.adsamcik.tracker.shared.base.database.openDatabasePreservingFiles
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

const val LEGACY_DATABASE_NAME = "main_database"
const val ACTIVE_DATABASE_NAME = "main_database_v27"

enum class LegacyImportStatus {
	NOT_STARTED,
	RUNNING,
	COMPLETE,
	FAILED,
}

data class LegacyDatabaseInfo(
	val file: File,
	val sourceVersion: Int,
	val sizeBytes: Long,
)

data class LegacyImportReport(
	val sourceVersion: Int,
	val importedRows: Map<String, Long>,
	val skippedRows: Map<String, Long>,
	val completedAtMs: Long? = null,
)

data class LegacyDatabaseState(
	val database: LegacyDatabaseInfo?,
	val importStatus: LegacyImportStatus,
	val report: LegacyImportReport?,
	val lastError: String?,
	val externallyExported: Boolean,
) {
	val canDelete: Boolean
		// A completed import does not yet preserve every released legacy table.
		// Keep the original until the person has a separate, completed copy.
		get() = database != null && externallyExported
}

class LegacyDatabaseException(
	message: String,
	cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Owns the released database file after v27 moves the active Room database to a new filename.
 *
 * The legacy file is never passed to the current Room schema. The only write performed before
 * reading/exporting it is SQLite's own WAL checkpoint/journal normalization, which changes no
 * logical rows or schema.
 */
class LegacyDatabaseRepository(
	context: Context,
	private val nowMillis: () -> Long = System::currentTimeMillis,
	private val sourceFileOverride: File? = null,
) {
	private val appContext = context.applicationContext
	private val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
	private val preservedFile: File get() = File(appContext.filesDir, "data-backup/legacy-database")
	private val releasedFile: File get() = appContext.getDatabasePath(LEGACY_DATABASE_NAME)
	private val databaseFile: File
		get() = sourceFileOverride ?: preservedFile.takeIf(File::isFile) ?: releasedFile

	/** The restore coordinator owns this AtomicFile. A committed journal fences cross-visit transfers. */
	val confirmedRestoreJournal: File
		get() = File(appContext.noBackupFilesDir, "data-restore/confirmed.properties")

	private fun existsOrUnknown(file: File) = !Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

	private fun restorePending(): Boolean {
		val journal = confirmedRestoreJournal
		return existsOrUnknown(journal) || existsOrUnknown(File(journal.path + ".bak"))
	}

	private fun ambiguousFamily(): Boolean =
		databaseFamily(preservedFile).any(::existsOrUnknown) && databaseFamily(releasedFile).any(::existsOrUnknown)

	private fun mayTransfer(): Boolean = sourceFileOverride == null && !restorePending() && !ambiguousFamily()

	val states: Flow<LegacyDatabaseState> = generation
		.map { currentState() }
		.distinctUntilChanged()

	/**
	 * Reports whether the released database's authoritative file still exists without opening it.
	 * Startup uses this before strict inspection so a corrupt-but-present vault remains a durable
	 * user-repair condition instead of being mistaken for a transient clean install failure.
	 */
	fun hasSourceDatabase(): Boolean = PROCESS_LOCK.withLock { databaseFile.isFile }

	/** No suspension while the process-wide family lock is held. The journal spans suspensions. */
	fun <T> withRestoreBoundary(operation: () -> T): T = PROCESS_LOCK.withLock {
		val preserved = preservedFile
		val released = releasedFile
		require(preserved.canonicalFile.toPath().startsWith(appContext.filesDir.canonicalFile.toPath()))
		// A preserved asset is copied as a single file. An orphaned released sidecar has no snapshot owner.
		val invalidPreserved = databaseFamily(preserved).drop(1).any(::existsOrUnknown) ||
			existsOrUnknown(File(preserved.path + ".bak")) ||
			(existsOrUnknown(preserved) && !preserved.isFile)
		val orphanedReleased = !released.isFile && databaseFamily(released).any(::existsOrUnknown)
		if (sourceFileOverride != null || ambiguousFamily() || invalidPreserved || orphanedReleased) {
			throw LegacyDatabaseException("Legacy data cannot be safely replaced")
		}
		operation()
	}

	/** Synchronous durability is required before any replacement or completion replay. */
	fun revokeExportForRestore() = PROCESS_LOCK.withLock {
		check(confirmedRestoreJournal.isFile)
		if (!preferences.edit().remove(KEY_EXPORTED).commit()) {
			throw LegacyDatabaseException("Legacy export permission could not be cleared")
		}
		notifyChanged()
	}

	/** Clear-all has its own explicit authority. It must still retire any old export bit. */
	fun clearPreservedForFullDeletion(discardStaging: () -> Unit) = PROCESS_LOCK.withLock {
		val file = preservedFile
		require(file.canonicalFile.toPath().startsWith(appContext.filesDir.canonicalFile.toPath()))
		check(preferences.edit().remove(KEY_EXPORTED).commit())
		discardStaging()
		if (file.exists() && !file.delete()) throw IOException("Preserved imported data could not be removed")
		notifyChanged()
	}

	/** Only a previously single released family can be retired by this non-suspending handoff. */
	fun replaceAfterConfirmedRestore(change: (File) -> Unit): Unit = withRestoreBoundary {
		val released = releasedFile
		val retireReleased = released.isFile
		revokeExportForRestore()
		try {
			change(preservedFile)
			// The only allowed second main is the just-verified publication from this locked handoff.
			check(confirmedRestoreJournal.isFile && released.isFile == retireReleased)
			check(databaseFamily(preservedFile).drop(1).none(::existsOrUnknown))
			if (retireReleased) removeReleasedSource(released)
		} finally {
			notifyChanged()
		}
	}

	private fun removeReleasedSource(released: File) {
		val owner = released.parentFile!!.canonicalFile.toPath()
		for (file in databaseFamily(released).reversed()) {
			require(file.canonicalFile.toPath().startsWith(owner))
			if (file.exists() && !file.delete()) {
				throw LegacyDatabaseException("Previous legacy data could not be removed")
			}
		}
	}

	fun currentState(): LegacyDatabaseState = PROCESS_LOCK.withLock {
		LegacyDatabaseState(
			// State observation must remain available for recovery UI even when SQLite cannot
			// inspect a corrupt source. Strict callers still use inspect()/prepareForRead().
			database = try {
				inspect()
			} catch (_: LegacyDatabaseException) {
				databaseFile.takeIf(File::isFile)?.let { file ->
					LegacyDatabaseInfo(
						file = file,
						sourceVersion = preferences.getInt(KEY_SOURCE_VERSION, 0),
						sizeBytes = databaseFamily(file)
							.sumOf { it.takeIf(File::isFile)?.length() ?: 0L },
					)
				}
			},
			importStatus = preferences.getString(KEY_STATUS, null)
				?.let { runCatching { LegacyImportStatus.valueOf(it) }.getOrNull() }
				?: LegacyImportStatus.NOT_STARTED,
			report = readReport(),
			lastError = preferences.getString(KEY_LAST_ERROR, null),
			externallyExported = preferences.getBoolean(KEY_EXPORTED, false) && mayTransfer(),
		)
	}

	fun inspect(): LegacyDatabaseInfo? = PROCESS_LOCK.withLock {
		val file = databaseFile
		if (!file.isFile) return@withLock null
		try {
			LegacyDatabaseInfo(
				file = file,
				sourceVersion = readVersion(file),
				sizeBytes = databaseFamily(file).sumOf { it.takeIf(File::isFile)?.length() ?: 0L },
			)
		} catch (error: android.database.sqlite.SQLiteException) {
			throw LegacyDatabaseException("The legacy database could not be opened", error)
		}
	}

	/** Checkpoints WAL and validates that the legacy file is a portable, healthy SQLite database. */
	fun prepareForRead(): LegacyDatabaseInfo = PROCESS_LOCK.withLock {
		val file = databaseFile
		if (!file.isFile) throw LegacyDatabaseException("No legacy database exists")
		try {
			openDatabasePreservingFiles(file, SQLiteDatabase.OPEN_READWRITE).use { database ->
				val version = database.version
				if (version <= 0) throw LegacyDatabaseException("The legacy database has no schema version")
				database.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
					if (!cursor.moveToFirst() || cursor.getInt(0) != 0) {
						throw LegacyDatabaseException("The legacy database WAL could not be checkpointed")
					}
				}
				database.rawQuery("PRAGMA journal_mode=DELETE", null).use { cursor ->
					if (!cursor.moveToFirst() ||
						!cursor.getString(0).equals("delete", ignoreCase = true)
					) {
						throw LegacyDatabaseException("The legacy database could not be made portable")
					}
				}
				checkIntegrity(database)
			}
		} catch (error: LegacyDatabaseException) {
			throw error
		} catch (error: android.database.sqlite.SQLiteException) {
			throw LegacyDatabaseException("The legacy database failed validation", error)
		}
		checkNotNull(inspect())
	}

	/**
	 * Copies a validated portable vault to [output]. This method owns and closes the destination so
	 * deletion is authorized only after the destination reports a successful close.
	 */
	fun export(output: OutputStream): LegacyDatabaseInfo {
		return PROCESS_LOCK.withLock {
			requireTransfer("Legacy export is unavailable during replacement")
			val info = prepareForRead()
			try {
				output.use { destination ->
					info.file.inputStream().use { input -> input.copyTo(destination) }
				}
			} catch (error: IOException) {
				throw LegacyDatabaseException("The legacy database could not be exported", error)
			}
			requireTransfer("Legacy data changed during export")
			preferences.edit { putBoolean(KEY_EXPORTED, true) }
			notifyChanged()
			info
		}
	}

	private fun requireTransfer(message: String) {
		if (!mayTransfer()) throw LegacyDatabaseException(message)
	}

	/** Deletes only the legacy database family, and only after external export. */
	fun delete(): Long = PROCESS_LOCK.withLock {
		requireTransfer("Legacy deletion is unavailable during replacement")
		val state = currentState()
		if (!state.canDelete) {
			throw LegacyDatabaseException(
				"The legacy database must be exported before it can be deleted",
			)
		}
		val files = databaseFamily(checkNotNull(state.database).file)
		val bytes = files.sumOf { it.takeIf(File::isFile)?.length() ?: 0L }
		// Remove expendable sidecars first so a failure cannot strand only WAL bytes after the
		// authoritative main file has already disappeared.
		(files.filter { it.name.endsWith("-wal") || it.name.endsWith("-shm") || it.name.endsWith("-journal") } +
			files.filterNot { it.name.endsWith("-wal") || it.name.endsWith("-shm") ||
                it.name.endsWith("-journal") }).forEach { file ->
			if (file.exists() && !file.delete()) {
				throw LegacyDatabaseException("Could not delete legacy database file ${file.name}")
			}
		}
		preferences.edit { clear() }
		notifyChanged()
		bytes
	}

	internal fun markRunning(sourceVersion: Int) = PROCESS_LOCK.withLock {
		if (sourceFileOverride != null) return@withLock
		preferences.edit {
			putString(KEY_STATUS, LegacyImportStatus.RUNNING.name)
			putInt(KEY_SOURCE_VERSION, sourceVersion)
			remove(KEY_LAST_ERROR)
		}
		notifyChanged()
	}

	internal fun markCopied(report: LegacyImportReport) = PROCESS_LOCK.withLock {
		if (sourceFileOverride != null) return@withLock
		writeReport(report)
		preferences.edit {
			putString(KEY_STATUS, LegacyImportStatus.RUNNING.name)
			remove(KEY_LAST_ERROR)
		}
		notifyChanged()
	}

	fun markComplete() = PROCESS_LOCK.withLock {
		if (sourceFileOverride != null) return@withLock
		val report = readReport()?.copy(completedAtMs = nowMillis())
		if (report != null) writeReport(report)
		preferences.edit {
			putString(KEY_STATUS, LegacyImportStatus.COMPLETE.name)
			remove(KEY_LAST_ERROR)
		}
		notifyChanged()
	}

	fun markFailed(error: Throwable) = PROCESS_LOCK.withLock {
		if (sourceFileOverride != null) return@withLock
		preferences.edit {
			putString(KEY_STATUS, LegacyImportStatus.FAILED.name)
			putString(KEY_LAST_ERROR, error::class.java.simpleName)
		}
		notifyChanged()
	}

	fun resetForRetry() = PROCESS_LOCK.withLock {
		preferences.edit {
			putString(KEY_STATUS, LegacyImportStatus.NOT_STARTED.name)
			remove(KEY_LAST_ERROR)
		}
		notifyChanged()
	}

	/** Keeps every operation touching the legacy database family mutually exclusive in-process. */
	internal fun <T> withFileFamilyLock(operation: () -> T): T = PROCESS_LOCK.withLock(operation)

	private fun readReport(): LegacyImportReport? {
		val sourceVersion = preferences.getInt(KEY_SOURCE_VERSION, 0)
		if (sourceVersion <= 0) return null
		return LegacyImportReport(
			sourceVersion = sourceVersion,
			importedRows = decodeCounts(preferences.getString(KEY_IMPORTED_COUNTS, null)),
			skippedRows = decodeCounts(preferences.getString(KEY_SKIPPED_COUNTS, null)),
			completedAtMs = preferences.getLong(KEY_COMPLETED_AT, 0L).takeIf { it > 0L },
		)
	}

	private fun writeReport(report: LegacyImportReport) {
		preferences.edit {
			putInt(KEY_SOURCE_VERSION, report.sourceVersion)
			putString(KEY_IMPORTED_COUNTS, encodeCounts(report.importedRows))
			putString(KEY_SKIPPED_COUNTS, encodeCounts(report.skippedRows))
			if (report.completedAtMs == null) remove(KEY_COMPLETED_AT)
			else putLong(KEY_COMPLETED_AT, report.completedAtMs)
		}
	}

	private fun readVersion(file: File): Int =
		openDatabasePreservingFiles(file, SQLiteDatabase.OPEN_READONLY)
			.use(SQLiteDatabase::getVersion)

	private fun checkIntegrity(database: SQLiteDatabase) {
		database.rawQuery("PRAGMA integrity_check", null).use { cursor ->
			if (!cursor.moveToFirst() || !cursor.getString(0).equals("ok", ignoreCase = true)) {
				throw LegacyDatabaseException("The legacy database integrity check failed")
			}
	}
	}

	private fun notifyChanged() {
		generation.value += 1L
	}

	private companion object {
		const val PREFERENCES_NAME = "legacy_database_v27"
		const val KEY_STATUS = "status"
		const val KEY_SOURCE_VERSION = "source_version"
		const val KEY_IMPORTED_COUNTS = "imported_counts"
		const val KEY_SKIPPED_COUNTS = "skipped_counts"
		const val KEY_COMPLETED_AT = "completed_at"
		const val KEY_LAST_ERROR = "last_error"
		const val KEY_EXPORTED = "exported"
		val PROCESS_LOCK = ReentrantLock()
		val generation = MutableStateFlow(0L)

		fun databaseFamily(file: File): List<File> = listOf(
			file,
			File(file.path + "-wal"),
			File(file.path + "-shm"),
			File(file.path + "-journal"),
		)

		fun encodeCounts(counts: Map<String, Long>): String = counts.entries
			.sortedBy(Map.Entry<String, Long>::key)
			.joinToString(separator = ";") { (table, count) -> "$table=$count" }

		fun decodeCounts(encoded: String?): Map<String, Long> = encoded
			.orEmpty()
			.split(';')
			.mapNotNull { entry ->
				val separator = entry.lastIndexOf('=')
				if (separator <= 0) return@mapNotNull null
				val count = entry.substring(separator + 1).toLongOrNull() ?: return@mapNotNull null
				entry.substring(0, separator) to count
			}
			.toMap()
	}
}
