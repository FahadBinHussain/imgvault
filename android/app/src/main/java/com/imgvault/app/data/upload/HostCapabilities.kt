package com.imgvault.app.data.upload

/**
 * The ONE generalized host capability list (1.0.67, his order Dec 18):
 * every host declares which kinds it can take, and the destination
 * sheet greys out — automatically, from the shared item's kind — the
 * hosts that cannot take THIS item. Unsupported hosts stay visible
 * with the reason on the row, never hidden.
 *
 * The sets are DERIVED from [ProviderCatalog] (the catalog port of
 * `packages/shared/providerCatalog.js`), never re-typed here, so a
 * catalog change moves the sheet with it:
 * - image = the catalog's image services + TeraBox (the pre-existing
 *   Android extra — the catalog lists TeraBox as a video host only,
 *   and offering it for images is kept Android behaviour);
 * - video = the catalog's video services;
 * - audio = the catalog's audio services (video hosts minus the
 *   video-only ones — Filemoon rejects audio);
 * - scene (3D) = the catalog's `threeDHost` services.
 *
 * Code reality, measured against the uploaders (Dec 18): Pixvid is an
 * IMAGE host (`PixvidUploader.uploadImage`, catalog image list) — the
 * queue mockup greyed it for an image, which was wrong; uDrop is
 * video/audio/3D with NO image leg (`UDropUploader.uploadVideo`).
 * ImgBB is image-only, Filemoon video-only, TeraBox and Telegram
 * take image + video + audio + 3D.
 */
enum class UploadKind(val label: String, val article: String) {
    IMAGE("Image", "this image"),
    VIDEO("Video", "this video"),
    AUDIO("Audio", "this audio file"),
    SCENE("3D", "this 3D file"),
    OTHER("File", "this file"),
    UNKNOWN("Shared link", "this item"),
}

/** the sheet's host order — the approved queue mockup, ImgBB last */
val DESTINATION_SHEET_ORDER: List<UploadDestination> = listOf(
    UploadDestination.TERABOX,
    UploadDestination.TELEGRAM,
    UploadDestination.FILEMOON,
    UploadDestination.UDROP,
    UploadDestination.PIXVID,
    UploadDestination.IMGBB,
)

/** which kinds one host can take — derived from the catalog, see above */
fun hostCapabilities(destination: UploadDestination): Set<UploadKind> {
    val key = destination.hostKey
    val kinds = linkedSetOf<UploadKind>()
    val imageKeys = ProviderCatalog.IMAGE_UPLOAD_SERVICES.map { it.key } + "terabox"
    if (key in imageKeys) kinds += UploadKind.IMAGE
    if (key in ProviderCatalog.VIDEO_UPLOAD_SERVICES.map { it.key }) kinds += UploadKind.VIDEO
    if (key in ProviderCatalog.AUDIO_UPLOAD_SERVICES.map { it.key }) kinds += UploadKind.AUDIO
    if (key in ProviderCatalog.THREE_D_HOST_KEYS) kinds += UploadKind.SCENE
    return kinds
}

/**
 * The capability line on a host row — "Image · Video · 3D", in kind
 * order, from the same derived set the greying uses. A host with no
 * kind at all says so instead of showing a blank line.
 */
fun capabilityLine(destination: UploadDestination): String {
    val kinds = hostCapabilities(destination)
    if (kinds.isEmpty()) return "No uploads"
    val order = listOf(UploadKind.IMAGE, UploadKind.VIDEO, UploadKind.AUDIO, UploadKind.SCENE)
    return order.filter { it in kinds }.joinToString(" · ") { it.label }
}

/** can this host take an item of this kind? Unknown kind = not yet known, nothing greyed. */
fun hostSupportsKind(destination: UploadDestination, kind: UploadKind): Boolean = when (kind) {
    UploadKind.UNKNOWN -> true
    // a plain file/document: only the two document-capable hosts —
    // TeraBox (any file) and Telegram (sendDocument). The image and
    // video hosts reject it server-side, so they grey out.
    UploadKind.OTHER -> destination == UploadDestination.TERABOX ||
        destination == UploadDestination.TELEGRAM
    else -> kind in hostCapabilities(destination)
}

/**
 * Why a host is greyed for this item, or null when it can take it —
 * "Video only · can't take this image", the mockup's wording. The
 * "only" form is used when the host takes exactly one kind.
 */
fun unsupportedKindReason(destination: UploadDestination, kind: UploadKind): String? {
    if (hostSupportsKind(destination, kind)) return null
    val kinds = hostCapabilities(destination)
    val only = kinds.singleOrNull()
    return if (only != null) {
        "${only.label} only · can't take ${kind.article}"
    } else {
        "${capabilityLine(destination)} · can't take ${kind.article}"
    }
}

private val SCENE_EXTENSIONS = setOf(
    "spz", "glb", "gltf", "obj", "fbx", "stl", "3mf", "usdz", "usd", "blend", "dae", "ply",
    "abc", "bvh",
)

/**
 * The shared audio extension list (`packages/shared/audioProviderLinks.js`
 * AUDIO_FILE_EXTENSIONS — .webm deliberately absent: it is a video
 * container as often as an audio one, so the mime decides).
 */
val AUDIO_EXTENSIONS = setOf(
    "m4a", "mp3", "wav", "opus", "ogg", "oga", "flac", "aac", "m4b", "weba", "aif", "aiff",
)

/** true when a file name looks like a song (the shared `isAudioFileName`) */
fun isAudioFileName(fileName: String): Boolean =
    fileName.substringAfterLast('.', "").trim().lowercase() in AUDIO_EXTENSIONS

/** true when a file name is a 3D model/scene file (the extension's THREE_D_EXT_RE) */
fun isSceneFileName(fileName: String): Boolean =
    fileName.substringAfterLast('.', "").trim().lowercase() in SCENE_EXTENSIONS

/**
 * The kind of a queued file, from its mime first and its name second
 * (a share can arrive with a blank or generic mime). A link row with
 * no file yet is [UploadKind.UNKNOWN] — the caller says so, the kind
 * is never guessed from the URL.
 */
fun uploadKindOf(mimeType: String, fileName: String): UploadKind {
    val mime = mimeType.trim().lowercase()
    when {
        mime.startsWith("image/") -> return UploadKind.IMAGE
        mime.startsWith("video/") -> return UploadKind.VIDEO
        mime.startsWith("audio/") -> return UploadKind.AUDIO
        mime.startsWith("model/") -> return UploadKind.SCENE
    }
    val extension = fileName.substringAfterLast('.', "").trim().lowercase()
    return when (extension) {
        in SCENE_EXTENSIONS -> UploadKind.SCENE
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif" -> UploadKind.IMAGE
        "mp4", "webm", "mov", "m4v", "mkv", "avi" -> UploadKind.VIDEO
        in AUDIO_EXTENSIONS -> UploadKind.AUDIO
        else -> UploadKind.OTHER
    }
}

/**
 * A multi-file share that is one 3D scene bundle (the extension's
 * SceneUploadDialog shape): exactly one `.spz`, at most one texture
 * `.webp`, at most one config `.json`, nothing else. Returns the
 * classified parts, or null when the share is not a bundle (the
 * files then queue individually, as before). The dialog requires
 * all three; the Gallery single-file 3D path allows a lone model —
 * so a bundle here needs only the .spz, texture/config ride along
 * when shared with it.
 */
data class SceneBundleParts(
    val spzName: String,
    val textureName: String = "",
    val configName: String = "",
)

fun classifySceneBundle(fileNames: List<String>): SceneBundleParts? {
    if (fileNames.size !in 2..3) return null
    var spz = ""
    var texture = ""
    var config = ""
    for (name in fileNames) {
        when (name.substringAfterLast('.', "").trim().lowercase()) {
            "spz" -> if (spz.isEmpty()) spz = name else return null
            "webp" -> if (texture.isEmpty()) texture = name else return null
            "json" -> if (config.isEmpty()) config = name else return null
            else -> return null
        }
    }
    if (spz.isEmpty()) return null
    return SceneBundleParts(spz, texture, config)
}

/**
 * A scene bundle found INSIDE a larger picker selection (parity
 * #5): the indexes of the .spz and its texture/config parts. The
 * rest of the selection queues file by file.
 */
data class SceneBundleSelection(
    val spzIndex: Int,
    val textureIndex: Int = -1,
    val configIndex: Int = -1,
) {
    val indexes: Set<Int>
        get() = setOf(spzIndex, textureIndex, configIndex).filter { it >= 0 }.toSet()
}

/**
 * Find one unambiguous scene bundle in a batch selection: exactly
 * one .spz, at most one texture .webp, at most one config .json,
 * and at least one part riding with the .spz (a lone .spz is just
 * a scene file). Two .spz files or two candidate textures/configs
 * are ambiguous — nothing is guessed into a bundle, every file
 * queues on its own.
 */
fun classifySceneBundleSelection(fileNames: List<String>): SceneBundleSelection? {
    fun indexesOf(extension: String): List<Int> = fileNames.indices.filter {
        fileNames[it].substringAfterLast('.', "").trim().lowercase() == extension
    }
    val spz = indexesOf("spz")
    val textures = indexesOf("webp")
    val configs = indexesOf("json")
    if (spz.size != 1 || textures.size > 1 || configs.size > 1) return null
    if (textures.isEmpty() && configs.isEmpty()) return null
    return SceneBundleSelection(
        spzIndex = spz.single(),
        textureIndex = textures.singleOrNull() ?: -1,
        configIndex = configs.singleOrNull() ?: -1,
    )
}
