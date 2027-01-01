package com.imgvault.app.data.upload

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.uploadQueueDataStore by preferencesDataStore(name = "upload_queue")

/** where a queued file goes: TeraBox (the main store) or Telegram (Bot API). */
@Serializable
/** Where a queued file goes. IMGBB (1.0.46) is images only — the extension's image host, a simple base64 POST. PIXVID (images), FILEMOON + UDROP (videos) are the extension's other hosts, ported the same way. */
enum class UploadDestination { TERABOX, TELEGRAM, IMGBB, PIXVID, FILEMOON, UDROP }

/**
 * A queued share: QUEUED until the user picks a destination and starts
 * it — or EXTRACTING while a shared reel / page link is being turned
 * into a file AFTER the pick (1.0.59: the modal's Upload tap runs the
 * extraction, never the share itself), after which it uploads. The
 * 1.0.41 direct-to-TeraBox upload is gone — the user picks the
 * destination, and the vault, in the modal.
 */
@Serializable
enum class UploadStatus { QUEUED, EXTRACTING, UPLOADING, DONE, FAILED }

/**
 * One item the user shared into the app.
 *
 * The file itself lives in the app's private storage
 * (`filesDir/upload-queue/<id>/<fileName>`), so the queue survives the
 * source app being killed, the share URI permission expiring, and the
 * ImgVault app itself being killed — the queue is the source of truth,
 * not a memory list. `sourceText` holds a shared URL / text when the
 * share carried no file at all.
 */
@Serializable
data class QueuedUpload(
    val id: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sourceApp: String,
    val sourceText: String = "",
    val localFileName: String = "",
    val status: UploadStatus = UploadStatus.QUEUED,
    /** the first picked host — kept for old rows / single-host reads */
    val destination: UploadDestination = UploadDestination.TERABOX,
    /**
     * Every picked host (parity #7 multi-host upload). Empty on a
     * row stored before multi-host existed — [effectiveDestinations]
     * then reads the single [destination], so old queue JSON keeps
     * its exact behaviour.
     */
    val destinations: List<UploadDestination> = emptyList(),
    val title: String = "",
    val progress: Int = 0,
    val error: String = "",
    val createdAtMs: Long = 0L,
    /** user chose "Upload anyway" after a duplicate block — skip the check */
    val ignoreDuplicate: Boolean = false,
    /** the last failure was a duplicate block (shows "Upload anyway") */
    val duplicateBlocked: Boolean = false,
    /** user picked "Upload to Secret Vault" in the modal — the worker encrypts + saves a vault item instead of a gallery row */
    val uploadToVault: Boolean = false,
    /** where the mime type came from — "Share intent MIME type" / "File extension" (1.0.50, stored as file_type_source) */
    val mimeTypeSource: String = "",
    /**
     * 3D scene bundle parts (1.0.69): when a multi-file share is one
     * scene (.spz + texture .webp + config .json), the row's file is
     * the .spz and these name the sibling files in the same queue
     * dir. Empty = not a bundle part.
     */
    val bundleTextureFileName: String = "",
    val bundleConfigFileName: String = "",
    /**
     * Collection + tags picked in the destination sheet (parity #8),
     * stored on the row BEFORE any download so the worker, the
     * extraction's extra files and a retry all apply the same pick.
     * Empty = no collection / no tags, the pre-#8 behaviour. The
     * name rides along only so the sheet can name the pick without
     * a second lookup; the id is what the insert writes.
     */
    val collectionId: String = "",
    val collectionName: String = "",
    val tags: List<String> = emptyList(),
    /** vault blob hosts picked in the sheet (parity #25); empty = fixed legs */
    val vaultHostKeys: List<String> = emptyList(),
    /**
     * Picker batch id (parity #5): rows added in one picker
     * selection share it, so the sheet's pick applies to the whole
     * batch. Empty = a lone share/paste row.
     */
    val batchId: String = "",
    /**
     * Partial-success warning (parity #7): the item saved, but
     * these host legs did not land — named on the DONE row.
     */
    val warning: String = "",
    /** journal identity for this start (parity #41); old rows decode empty */
    val runId: String = "",
    /** when the user actually started work; 0 = still waiting for the pick */
    val workRequestedAtMs: Long = 0L,
    val startedAtMs: Long = 0L,
    val heartbeatAtMs: Long = 0L,
    val attemptCount: Int = 0,
    /** live upload phase ("Uploading chunk 1/2"); blank when not uploading (1.0.95) */
    val phase: String = "",
    /**
     * The gallery row the upload landed as + its content hash
     * (1.0.104), stored at DONE so the DONE-queue sweep can verify
     * the success exactly instead of by queue-derived id + size.
     * Blank on rows finished before 1.0.104 and on vault uploads.
     */
    val landedGalleryId: String = "",
    val landedSha256: String = "",
    /**
     * The DONE sweep flipped this row from a false success to
     * needs-attention (1.0.104): the queue offers Repair
     * (re-download from the stored shared link) instead of Retry.
     */
    val needsRepair: Boolean = false,
) {
    /** every picked host; old rows read their single [destination] */
    val effectiveDestinations: List<UploadDestination>
        get() = destinations.distinct().ifEmpty { listOf(destination) }

    /** a share that carried only a URL / text, no file */
    val isLinkOnly: Boolean get() = localFileName.isEmpty() && sourceText.isNotBlank()

    /** a 3D scene bundle row (texture and/or config rode along with the .spz) */
    val isSceneBundle: Boolean
        get() = bundleTextureFileName.isNotEmpty() || bundleConfigFileName.isNotEmpty()
}

/**
 * The share queue: persistent, and the only place a shared file lives.
 *
 * The queue is a JSON array in DataStore (no Room — the list is small and
 * the app already uses DataStore), and each file is copied into internal
 * storage at intake, so a queued item is fully self-contained. WorkManager
 * reads the same queue, so an upload keeps going (and can be retried) even
 * after Xiaomi kills the app.
 *
 * `savedLinkChecker` is the Neon half of the link-dup check at intake
 * (1.0.50) — `GalleryRepository.hasSavedLinkByUrl`, wired in by
 * [com.imgvault.app.core.ServiceLocator]. Null in tests / when no
 * checker is wired: then only the local queue half runs.
 */
/** picker intake outcome — unreadable files are counted, never silent */
data class PickerIntakeResult(
    val queued: List<QueuedUpload>,
    val requestedFiles: Int,
    val unreadableFiles: Int,
)

class UploadQueue(
    private val context: Context,
    private val savedLinkChecker: (suspend (String) -> Boolean)? = null,
    private val logStore: UploadLogStore? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val key = stringPreferencesKey("queued_uploads")
    private val tag = "ImgVault"

    val items: Flow<List<QueuedUpload>> =
        context.uploadQueueDataStore.data.map { prefs ->
            val raw = prefs[key].orEmpty()
            if (raw.isBlank()) emptyList()
            else runCatching { json.decodeFromString<List<QueuedUpload>>(raw) }.getOrDefault(emptyList())
        }

    suspend fun list(): List<QueuedUpload> = items.first()

    suspend fun get(id: String): QueuedUpload? = list().firstOrNull { it.id == id }

    private suspend fun saveAll(items: List<QueuedUpload>) {
        context.uploadQueueDataStore.edit { prefs ->
            prefs[key] = json.encodeToString(items)
        }
    }

    suspend fun add(item: QueuedUpload) {
        val all = list().toMutableList()
        all.removeAll { it.id == item.id }
        all.add(0, item)
        saveAll(all)
    }

    suspend fun update(item: QueuedUpload) {
        val all = list().toMutableList()
        val i = all.indexOfFirst { it.id == item.id }
        if (i >= 0) all[i] = item else all.add(0, item)
        saveAll(all)
    }

    /**
     * Update only when [runId] is still the row's current run.
     * WorkManager REPLACE can cancel an older worker after a newer
     * start has already written its run id; the old worker must
     * never overwrite the new run's state.
     */
    suspend fun updateIfRun(item: QueuedUpload, runId: String): Boolean {
        if (runId.isNotEmpty()) {
            val current = get(item.id) ?: return false
            if (current.runId != runId) return false
        }
        update(item)
        return true
    }

    /** progress + journal heartbeat, read-modify-write on the current row */
    suspend fun updateProgress(id: String, runId: String, progress: Int, phase: String? = null) {
        val current = get(id) ?: return
        if (runId.isNotEmpty() && current.runId != runId) return
        update(
            current.copy(
                progress = progress.coerceIn(0, 100),
                phase = phase ?: current.phase,
                heartbeatAtMs = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun remove(id: String) {
        saveAll(list().filter { it.id != id })
        queueDir(id).deleteRecursively()
    }

    /** the private dir holding one queued item's file */
    fun queueDir(id: String): File = File(context.filesDir, "upload-queue/$id")

    /** the local file for a queued item (null when it is a link-only share) */
    fun localFile(item: QueuedUpload): File? =
        if (item.localFileName.isEmpty()) null
        else File(queueDir(item.id), item.localFileName)

    /**
     * A file already downloaded into another row's queue dir (a 2nd+
     * image from one shared link) becomes its own QUEUED row, in its
     * own dir. The file is MOVED, not copied — the source dir belongs
     * to the link row and must not keep a stray copy.
     */
    suspend fun addDownloadedFile(
        file: File,
        sourceApp: String,
        sourceText: String,
        mimeType: String,
        destination: UploadDestination,
        /** the link row's sheet pick (parity #8) — extra files inherit it */
        collectionId: String = "",
        collectionName: String = "",
        tags: List<String> = emptyList(),
        /** the link row's multi-host pick (parity #7) — extra files inherit it */
        destinations: List<UploadDestination> = emptyList(),
        batchId: String = "",
    ): QueuedUpload {
        val item = QueuedUpload(
            id = UUID.randomUUID().toString(),
            fileName = file.name,
            mimeType = mimeType,
            sizeBytes = file.length(),
            localFileName = file.name,
            title = file.nameWithoutExtension,
            sourceApp = sourceApp,
            sourceText = sourceText,
            destination = destination,
            createdAtMs = System.currentTimeMillis(),
            mimeTypeSource = "File extension",
            collectionId = collectionId,
            collectionName = collectionName,
            tags = tags,
            destinations = destinations,
            batchId = batchId,
        )
        val dest = File(queueDir(item.id).apply { mkdirs() }, file.name)
        if (!file.renameTo(dest)) {
            file.copyTo(dest, overwrite = true)
            file.delete()
        }
        add(item)
        return item
    }


    /**
     * Queue one text/link row (share text or a pasted URL, parity
     * #6) with the link-dup check at intake. Nothing downloads
     * here — the sheet pick still comes first.
     */
    private suspend fun queueTextItem(text: String, sourceApp: String): QueuedUpload {
        // LINK-DUP AT INTAKE (1.0.50): a re-shared link must fail
        // HERE, before any extraction or download — the extension's
        // hasSavedLinkByUrl, same canonicalization, same active-only
        // rule. Plain shared text is not a URL and skips the check.
        val trimmed = text.trim()
        if (isRealHttpUrl(trimmed)) {
            val queuedDup = findQueuedLinkDuplicate(trimmed, list())
            if (queuedDup != null) {
                throw LinkAlreadySavedException(
                    "Already saved — this link is already waiting in your upload queue: ${trimmed.take(120)}",
                )
            }
            val checker = savedLinkChecker
            if (checker != null) {
                // Neon unreachable / unconfigured is NOT a dup — the
                // check cannot run, so say so loudly and let the
                // share through; the upload itself still fails loudly
                // when Neon is really missing.
                val saved = runCatching { checker(trimmed) }
                    .onFailure { Log.w(tag, "upload queue: link-dup check could not run (${it.message}) — sharing anyway") }
                    .getOrNull()
                if (saved == true) {
                    throw LinkAlreadySavedException(
                        "Already saved — this link is already in your gallery: ${trimmed.take(120)}",
                    )
                }
            }
        }
        val item = QueuedUpload(
            id = UUID.randomUUID().toString(),
            fileName = text.take(80),
            mimeType = "text/plain",
            sizeBytes = text.length.toLong(),
            sourceApp = sourceApp,
            sourceText = text,
            createdAtMs = System.currentTimeMillis(),
        )
        add(item)
        return item
    }

    /** Paste-URL intake (parity #6): the same link row a share makes. */
    suspend fun enqueuePastedUrl(url: String): QueuedUpload = withContext(Dispatchers.IO) {
        val trimmed = url.trim()
        require(isRealHttpUrl(trimmed)) {
            "That is not a web link — paste an http(s) URL."
        }
        queueTextItem(trimmed, "Paste URL")
    }

    /**
     * ACTION_VIEW intake (parity #44): another app asked ImgVault
     * to open this file. It queues exactly like a share — copied
     * into queue storage, destination picked in the sheet before
     * anything uploads. Returns null when the file cannot be read.
     */
    suspend fun enqueueView(uri: Uri): QueuedUpload? = withContext(Dispatchers.IO) {
        enqueueStream(uri, "Open with")
    }

    /**
     * In-app file picker intake (parity #5): every picked file is
     * copied into its own queue row under one batch id, so the
     * destination sheet's pick applies to the whole selection. A
     * scene bundle inside the selection (.spz + texture/config)
     * queues as ONE scene row; the rest queue file by file. A file
     * that cannot be copied is named in the log and skipped — the
     * caller compares counts and says so loudly.
     */
    suspend fun enqueuePickedFiles(uris: List<Uri>): PickerIntakeResult =
        withContext(Dispatchers.IO) {
            if (uris.isEmpty()) return@withContext PickerIntakeResult(emptyList(), 0, 0)
            val batchId = UUID.randomUUID().toString()
            val names = uris.map { displayName(it) }
            val selection = classifySceneBundleSelection(names)
            val queued = mutableListOf<QueuedUpload>()
            if (selection != null) {
                val bundleUris = selection.indexes.sorted().map { uris[it] }
                val bundleNames = selection.indexes.sorted().map { names[it] }
                val parts = SceneBundleParts(
                    spzName = names[selection.spzIndex],
                    textureName = selection.textureIndex.takeIf { it >= 0 }
                        ?.let { names[it] }.orEmpty(),
                    configName = selection.configIndex.takeIf { it >= 0 }
                        ?.let { names[it] }.orEmpty(),
                )
                enqueueSceneBundle(bundleUris, bundleNames, parts, "File picker", batchId)
                    ?.let { queued.add(it) }
            }
            for ((index, uri) in uris.withIndex()) {
                if (selection != null && index in selection.indexes) continue
                enqueueStream(uri, "File picker", batchId)?.let { queued.add(it) }
            }
            val expectedRows = uris.size - (selection?.indexes?.size?.minus(1) ?: 0)
            val unreadable = (expectedRows - queued.size).coerceAtLeast(0)
            Log.d(tag, "upload queue: picker queued ${queued.size} row(s) from ${uris.size} file(s), $unreadable unreadable")
            PickerIntakeResult(queued, uris.size, unreadable)
        }

    /**
     * Take a share intent and put every shared file / text into the queue.
     *
     * Files are COPIED into internal storage at intake — the content URI
     * permission dies with the share, and the source app may be killed, so
     * holding the URI alone would leave a queue of dead links. Returns the
     * items queued (the first is the modal's auto-open target, 1.0.59);
     * a link share is enqueued un-extracted — nothing downloads here.
     * A share that carries nothing readable fails loudly (returns empty
     * and logs why) instead of queueing a ghost.
     */
    suspend fun enqueueShare(intent: Intent): List<QueuedUpload> = withContext(Dispatchers.IO) {
        val sourceApp = intent.getStringExtra("android.intent.extra.SENDING_PACKAGE")
            ?: intent.`package`
            ?: "another app"
        val queued = mutableListOf<QueuedUpload>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val stream = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                if (stream != null) {
                    enqueueStream(stream, sourceApp, sourceText = text)?.let { queued.add(it) }
                } else if (text.isNotBlank()) {
                    queued.add(queueTextItem(text, sourceApp))
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val streams = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                // A 3D scene bundle (.spz + texture .webp + config
                // .json shared together) is ONE item, not three —
                // the extension's SceneUploadDialog shape. Anything
                // else queues file by file, as before.
                val names = streams.map { displayName(it) }
                val bundle = classifySceneBundle(names)
                if (bundle != null) {
                    enqueueSceneBundle(streams, names, bundle, sourceApp)?.let { queued.add(it) }
                } else {
                    for (stream in streams) {
                        enqueueStream(stream, sourceApp)?.let { queued.add(it) }
                    }
                }
                if (streams.isEmpty()) {
                    val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                    if (text.isNotBlank()) queued.add(queueTextItem(text, sourceApp))
                }
            }
        }
        Log.d(tag, "upload queue: enqueued ${queued.size} item(s) from $sourceApp")
        queued
    }

    /**
     * Start (or re-start) the upload for one queued item — the single
     * path the queue modal uses, so a share and a tap can never enqueue
     * the same item twice differently. The work is unique per queue id
     * (REPLACE), and the worker runs as a foreground service, so the
     * upload keeps going after the app is closed or Xiaomi kills it.
     * `uploadToVault` routes the worker to the encrypted vault save
     * instead of the gallery insert; the destination is nominal there
     * (the vault legs are fixed: TeraBox + Telegram when configured).
     */
    suspend fun startUpload(
        item: QueuedUpload,
        destination: UploadDestination,
        title: String,
        uploadToVault: Boolean = false,
        /** the sheet's collection/tag pick (parity #8); null = keep the row's */
        collectionId: String? = null,
        collectionName: String? = null,
        tags: List<String>? = null,
        vaultHostKeys: List<String>? = null,
        /** every picked host (parity #7); null = just [destination] */
        destinations: List<UploadDestination>? = null,
    ) {
        val picked = destinations?.distinct()?.ifEmpty { listOf(destination) }
            ?: listOf(destination)
        val now = System.currentTimeMillis()
        val runId = UUID.randomUUID().toString()
        val started = item.copy(
            destination = picked.first(),
            destinations = picked,
            title = title.ifBlank { item.title },
            status = UploadStatus.QUEUED,
            progress = 0,
            error = "",
            warning = "",
            uploadToVault = uploadToVault,
            collectionId = collectionId ?: item.collectionId,
            collectionName = collectionName ?: item.collectionName,
            tags = tags ?: item.tags,
            vaultHostKeys = vaultHostKeys ?: item.vaultHostKeys,
            needsRepair = false,
            runId = runId,
            workRequestedAtMs = now,
            startedAtMs = 0L,
            heartbeatAtMs = now,
            attemptCount = item.attemptCount + 1,
        )
        update(started)
        logStore?.appendQuietly(
            uploadLogEntry(
                started,
                UploadLogStatus.STARTED,
                "Upload started to ${uploadLogHosts(started).joinToString(", ")}.",
                runId = runId,
                nowMs = now,
            ),
        )
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setInputData(
                workDataOf(
                    UploadWorker.KEY_QUEUE_ID to item.id,
                    UploadWorker.KEY_RUN_ID to runId,
                ),
            )
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(
                UploadWorker.uniqueName(item.id),
                ExistingWorkPolicy.REPLACE,
                request,
            )
    }

    /** the sender's display name for a shared stream, as a plain file name */
    private fun displayName(uri: Uri): String {
        var name = ""
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIdx >= 0) {
                    name = cursor.getString(nameIdx).orEmpty()
                }
            }
        }
        if (name.isBlank()) {
            name = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
                .ifBlank { "shared-${System.currentTimeMillis()}" }
        }
        // keep the name a plain file name (no path separators from the sender)
        return name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "shared-file" }
    }

    /** copy one shared stream to [outFile]; bytes copied, or null when unreadable */
    private fun copyStream(uri: Uri, outFile: File): Long? {
        return try {
            val input = context.contentResolver.openInputStream(uri) ?: return null
            input.use {
                FileOutputStream(outFile).use { output -> it.copyTo(output) }
            }
            outFile.length().takeIf { it > 0 }
        } catch (e: Exception) {
            Log.w(tag, "upload queue: could not copy shared file $uri: ${e.message}")
            null
        }
    }

    /** copy one shared stream into internal storage and queue it; null when it cannot be copied */
    private suspend fun enqueueStream(uri: Uri, sourceApp: String, batchId: String = "", sourceText: String = ""): QueuedUpload? {
        val id = UUID.randomUUID().toString()
        val mime = context.contentResolver.getType(uri).orEmpty()
            .ifBlank { "application/octet-stream" }
        val name = displayName(uri)
        val dir = queueDir(id).apply { mkdirs() }
        val bytes = copyStream(uri, File(dir, name)) ?: run {
            dir.deleteRecursively()
            return null
        }
        val item = QueuedUpload(
            id = id,
            fileName = name,
            mimeType = mime,
            sizeBytes = bytes,
            sourceApp = sourceApp,
            // a file share can carry the post link as text — keep
            // it on the row so the queue shows which link was shared
            sourceText = sourceText,
            localFileName = name,
            title = name.substringBeforeLast('.'),
            // the extension's song default host (1.0.70)
            destination = if (uploadKindOf(mime, name) == UploadKind.AUDIO) {
                UploadDestination.UDROP
            } else {
                UploadDestination.TERABOX
            },
            createdAtMs = System.currentTimeMillis(),
            mimeTypeSource = if (sourceApp == "File picker") {
                "File picker MIME type"
            } else {
                "Share intent MIME type"
            },
            batchId = batchId,
        )
        add(item)
        return item
    }

    /**
     * A 3D scene bundle shared together (.spz + texture + config):
     * ONE queue row, all parts copied into its dir, the .spz as the
     * row's file. A part that cannot be copied fails the whole
     * bundle loudly (logged, nothing queued) — a scene missing its
     * texture silently would upload broken.
     */
    private suspend fun enqueueSceneBundle(
        streams: List<Uri>,
        names: List<String>,
        bundle: SceneBundleParts,
        sourceApp: String,
        batchId: String = "",
    ): QueuedUpload? {
        val id = UUID.randomUUID().toString()
        val dir = queueDir(id).apply { mkdirs() }
        var spzBytes = 0L
        for ((uri, name) in streams.zip(names)) {
            val bytes = copyStream(uri, File(dir, name)) ?: run {
                Log.w(tag, "upload queue: scene bundle part $name could not be copied — bundle not queued")
                dir.deleteRecursively()
                return null
            }
            if (name == bundle.spzName) spzBytes = bytes
        }
        val item = QueuedUpload(
            id = id,
            fileName = bundle.spzName,
            mimeType = "model/spz",
            sizeBytes = spzBytes,
            sourceApp = sourceApp,
            localFileName = bundle.spzName,
            title = bundle.spzName.substringBeforeLast('.'),
            createdAtMs = System.currentTimeMillis(),
            mimeTypeSource = "File extension",
            bundleTextureFileName = bundle.textureName,
            bundleConfigFileName = bundle.configName,
            batchId = batchId,
        )
        add(item)
        Log.d(tag, "upload queue: scene bundle queued (${bundle.spzName} + texture=${bundle.textureName} config=${bundle.configName})")
        return item
    }

}
