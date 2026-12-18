package com.imgvault.app.data.upload

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.uploadLogDataStore by preferencesDataStore(name = "upload_logs")

enum class UploadLogStatus { STARTED, SUCCESS, WARNING, FAILED, RETRY, RECOVERED, INFO }

/**
 * One durable upload-history line (parity #40).
 *
 * The queue row is working state and gets cleared; this is the
 * archive the extension's Logs page keeps. Hosts/result/reason/time
 * are stored, never credentials. Messages pass through
 * [sanitizeUploadLogMessage] before they land here.
 */
@Serializable
data class UploadLogEntry(
    val id: String = UUID.randomUUID().toString(),
    val queueId: String = "",
    val runId: String = "",
    val itemTitle: String = "",
    val fileName: String = "",
    val hosts: List<String> = emptyList(),
    val status: String = UploadLogStatus.INFO.name,
    val message: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
)

const val UPLOAD_LOG_MAX_ENTRIES = 200
const val UPLOAD_LOG_MAX_AGE_MS = 90L * 24 * 60 * 60 * 1000

/** bounded retention: newest first, age + count caps, duplicate ids collapse */
fun appendUploadLogEntry(
    existing: List<UploadLogEntry>,
    entry: UploadLogEntry,
    nowMs: Long = entry.createdAtMs,
    maxEntries: Int = UPLOAD_LOG_MAX_ENTRIES,
    maxAgeMs: Long = UPLOAD_LOG_MAX_AGE_MS,
): List<UploadLogEntry> {
    val clean = entry.copy(
        itemTitle = entry.itemTitle.trim().take(160),
        fileName = entry.fileName.trim().take(200),
        hosts = entry.hosts.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        message = sanitizeUploadLogMessage(entry.message),
    )
    return (listOf(clean) + existing.filter { it.id != clean.id })
        .filter { nowMs - it.createdAtMs <= maxAgeMs }
        .sortedByDescending { it.createdAtMs }
        .take(maxEntries.coerceAtLeast(1))
}

/**
 * Log text is user-visible history, not a debug dump: strip URL
 * queries (signed links live there) and credential-shaped values,
 * then bound the length. The reason stays readable; the secret
 * does not.
 */
fun sanitizeUploadLogMessage(raw: String): String {
    var text = raw.trim()
    text = text.replace(Regex("""https?://[^\s?#]+(?:\?[^\s#]*)?""")) { match ->
        match.value.substringBefore('?')
    }
    text = text.replace(
        Regex("""(?i)\b(token|api[_-]?key|password|cookie|authorization|secret|jsToken|bdstoken)\b\s*[:=]\s*[^\s,;]+"""),
        "$1=[redacted]",
    )
    text = text.replace(Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+"""), "Bearer [redacted]")
    return text.take(600)
}

fun uploadLogHosts(item: QueuedUpload): List<String> =
    if (item.uploadToVault) {
        item.vaultHostKeys.ifEmpty { listOf("vault") }
    } else {
        item.effectiveDestinations.map { it.name.lowercase() }
    }

fun uploadLogEntry(
    item: QueuedUpload,
    status: UploadLogStatus,
    message: String,
    runId: String = item.runId,
    nowMs: Long = System.currentTimeMillis(),
): UploadLogEntry = UploadLogEntry(
    queueId = item.id,
    runId = runId,
    itemTitle = item.title.ifBlank { item.fileName },
    fileName = item.fileName,
    hosts = uploadLogHosts(item),
    status = status.name,
    message = message,
    createdAtMs = nowMs,
)

class UploadLogStore(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }
    private val key = stringPreferencesKey("upload_log_entries")
    private val mutex = Mutex()

    val entries: Flow<List<UploadLogEntry>> =
        context.uploadLogDataStore.data.map { prefs ->
            val raw = prefs[key].orEmpty()
            if (raw.isBlank()) {
                emptyList()
            } else {
                runCatching { json.decodeFromString<List<UploadLogEntry>>(raw) }
                    .getOrDefault(emptyList())
            }
        }

    suspend fun list(): List<UploadLogEntry> = entries.first()

    suspend fun append(entry: UploadLogEntry) {
        mutex.withLock {
            val next = appendUploadLogEntry(list(), entry)
            context.uploadLogDataStore.edit { prefs ->
                prefs[key] = json.encodeToString(next)
            }
        }
    }

    /** append without letting a history-write failure break the upload itself */
    suspend fun appendQuietly(entry: UploadLogEntry) {
        runCatching { append(entry) }
            .onFailure { Log.w("ImgVault", "upload log write failed: ${it.message}") }
    }

    suspend fun clear() {
        mutex.withLock {
            context.uploadLogDataStore.edit { prefs -> prefs.remove(key) }
        }
    }
}
