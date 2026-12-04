package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.trash.TelegramDeleteOutcome
import com.imgvault.app.data.trash.TrashLogic
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody

/**
 * Upload a file to Telegram with the Bot API (`sendDocument`), the same
 * call the extension uses for vault blobs.
 *
 * The Bot API caps a single upload at 50 MB — a bigger file fails loudly
 * naming the cap instead of dying mid-stream. The returned file_id is the
 * durable handle the gallery row keeps (only Bot API-issued file_ids are
 * durable; Telethon/Pyrogram ones die in ~22h — never refresh them).
 */
class TelegramUploader(private val http: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    data class TelegramUploadResult(
        val fileId: String,
        val messageId: Long,
        val fileName: String,
    )

    suspend fun uploadDocument(
        token: String,
        channelId: String,
        file: File,
        fileName: String,
        caption: String = "",
        onProgress: suspend (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): TelegramUploadResult = withContext(Dispatchers.IO) {
        if (token.isBlank()) {
            throw ImgVaultException("No Telegram bot token is configured — add it in Settings.")
        }
        if (channelId.isBlank()) {
            throw ImgVaultException("No Telegram channel is configured — add it in Settings.")
        }
        val size = file.length()
        if (size > TELEGRAM_UPLOAD_CAP_BYTES) {
            throw ImgVaultException(
                "Telegram refuses files over 50 MB (this one is ${size / 1024 / 1024} MB) — " +
                    "use TeraBox for it instead.",
            )
        }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", channelId)
            .addFormDataPart(
                "document", fileName,
                file.asRequestBody("application/octet-stream".toMediaType()),
            )
            .apply { if (caption.isNotBlank()) addFormDataPart("caption", caption) }
            .build()
        val req = Request.Builder()
            .url("https://api.telegram.org/bot$token/sendDocument")
            .post(body)
            .build()
        val respBody = http.newCall(req).execute().use { it.body?.string().orEmpty() }
        val root = runCatching { json.parseToJsonElement(respBody).jsonObject }.getOrNull()
            ?: throw ImgVaultException("Telegram sendDocument answered with something that is not JSON.")
        if (root["ok"]?.jsonPrimitive?.content != "true") {
            throw ImgVaultException(
                "Telegram refused the upload: " +
                    (root["description"]?.jsonPrimitive?.content.orEmpty().ifBlank { "unknown error" }),
            )
        }
        val result = root["result"]?.jsonObject
        val document = result?.get("document")?.jsonObject
        val fileId = document?.get("file_id")?.jsonPrimitive?.content.orEmpty()
        val messageId = result?.get("message_id")?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
        if (fileId.isEmpty()) {
            throw ImgVaultException("Telegram accepted the file but returned no file_id.")
        }
        onProgress(size, size)
        TelegramUploadResult(fileId = fileId, messageId = messageId, fileName = fileName)
    }

    /**
     * Delete one channel post (`deleteMessage`) — the only way the Bot API
     * removes a Telegram copy. The error description decides the outcome
     * ([TrashLogic.classifyTelegramDelete]): "message to delete not found"
     * is verifiable absence, "message can't be deleted" is the 48h window
     * (Android has no native host to ask, so the caller throws and the row
     * stays — see `HostDeleter`).
     */
    suspend fun deleteMessage(
        token: String,
        channelId: String,
        messageId: Long,
    ): TelegramDeleteOutcome = withContext(Dispatchers.IO) {
        if (token.isBlank()) {
            throw ImgVaultException("No Telegram bot token is configured — add it in Settings.")
        }
        if (channelId.isBlank()) {
            throw ImgVaultException("No Telegram channel is configured — add it in Settings.")
        }
        val body = FormBody.Builder()
            .add("chat_id", channelId)
            .add("message_id", messageId.toString())
            .build()
        val req = Request.Builder()
            .url("https://api.telegram.org/bot$token/deleteMessage")
            .post(body)
            .build()
        val respBody = http.newCall(req).execute().use { it.body?.string().orEmpty() }
        parseDeleteMessageResponse(respBody)
    }

    companion object {
        /** Bot API sendDocument cap — a bigger file is refused, not truncated. */
        const val TELEGRAM_UPLOAD_CAP_BYTES = 50L * 1024 * 1024
    }
}

/**
 * Pure parse of a Bot API `deleteMessage` answer — the description
 * decides the outcome ([TrashLogic.classifyTelegramDelete]). Pinned by
 * `TelegramUploaderTest`: the "message to delete not found" body is the
 * 48h retry-release path — a post the user deleted by hand in the
 * channel answers exactly that, maps to AlreadyGone, and
 * `HostDeleter.deleteTelegramPost` lets the row delete go ahead instead
 * of throwing and keeping it in trash forever.
 */
fun parseDeleteMessageResponse(respBody: String): TelegramDeleteOutcome {
    val json = Json { ignoreUnknownKeys = true }
    val root = runCatching { json.parseToJsonElement(respBody).jsonObject }.getOrNull()
        ?: return TelegramDeleteOutcome.Failed(
            "Telegram deleteMessage answered with something that is not JSON.",
        )
    if (root["ok"]?.jsonPrimitive?.content == "true") {
        return TelegramDeleteOutcome.Deleted
    }
    val description = root["description"]?.jsonPrimitive?.content.orEmpty()
    return TrashLogic.classifyTelegramDelete(description)
}
