package com.imgvault.app.ui.gallery

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.coroutines.runCatchingCancellable
import com.imgvault.app.core.terabox.TeraBoxMintOutcome
import com.imgvault.app.core.terabox.pickMintFailure
import com.imgvault.app.core.terabox.teraBoxMintCrashFailure
import com.imgvault.app.data.link.LinkPreviewRefreshResult
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.LinkMediaExtractor

/**
 * The candidate chain + self-heal behind every item picture — ONE
 * machinery, drawn by the gallery tile AND the detail screen
 * (parity #34: detail used to load exactly one URL, so a dead link
 * was a broken pane while the tile behind it healed fine).
 *
 * The chain (1.0.61): host thumb → host full image → video poster →
 * TeraBox-only still dlink → source image
 * ([MediaItem.tileImageCandidates]; links use
 * [MediaItem.linkPreviewCandidates]). Each failure advances the
 * chain; only when every candidate has failed does the heal run —
 * a link re-scrapes its page (plain fetch, then the rendered page
 * as the labelled second method, 1.0.65), anything on TeraBox
 * mints a fresh thumbnail/dlink (refreshing the page context and
 * retrying once on a verify/login failure, 1.0.63). The outcome is
 * always named: a healed URL, or the exact reason + Retry.
 */
class HealedImageState internal constructor(
    private val item: MediaItem,
    val baseCandidates: List<String>,
) {
    var freshCandidates by mutableStateOf<List<String>>(emptyList())
        internal set
    var candidateIndex by mutableIntStateOf(0)
        internal set
    var triedFresh by mutableStateOf(false)
        internal set
    // Retry bumps this to re-run the heal effect. triedFresh itself
    // must NEVER be a LaunchedEffect key: the effect sets it true as
    // its first step, which cancelled the effect's own coroutine —
    // and runCatching swallowed that cancellation into the tile as
    // "TeraBox refresh crashed: The composition…" (1.0.63).
    var healAttempt by mutableIntStateOf(0)
        internal set
    var refreshNote by mutableStateOf<String?>(null)
        internal set
    var refreshNeedsLogin by mutableStateOf(false)
        internal set

    val isLink: Boolean get() = item.isLink
    val candidates: List<String> get() = (baseCandidates + freshCandidates).distinct()
    val currentCandidate: String? get() = candidates.getOrNull(candidateIndex)
    val exhausted: Boolean get() = currentCandidate == null

    /** the picture on screen failed — walk to the next candidate */
    fun onCandidateFailed() {
        Log.w(
            "ImgVault",
            "image candidate failed (${candidateIndex + 1}/${candidates.size}): $currentCandidate",
        )
        candidateIndex += 1
    }

    /** re-try every candidate and re-run the heal, in place */
    fun retry() {
        candidateIndex = 0
        freshCandidates = emptyList()
        triedFresh = false
        refreshNote = null
        refreshNeedsLogin = false
        healAttempt++
    }

    /** why there is no picture — specific, never a mute placeholder */
    fun failureReason(videoFrameFailed: Boolean = false): String = when {
        refreshNote != null -> refreshNote.orEmpty()
        isLink && baseCandidates.isEmpty() -> "No preview image saved for this link"
        isLink -> "Preview failed to load"
        item.isVideo && videoFrameFailed -> "Video frame failed to load"
        item.isVideo -> "No thumbnail for this video"
        baseCandidates.isEmpty() -> "No image link saved for this item"
        else -> "Image failed to load from every host"
    }

    /** whether the fallback offers Retry (there is something to retry) */
    val showActions: Boolean
        get() = exhausted &&
            (candidates.isNotEmpty() || isLink ||
                item.teraboxFsId.isNotEmpty() || item.teraboxPath.isNotEmpty())
}

/**
 * Remember the heal state for [item] and run the heal effect.
 *
 * [firstCandidates] ride at the head of the chain — detail passes
 * the full-size display URL there so zoom never starts from a
 * thumbnail, then the tile chain behind it. [healGate] pauses the
 * heal while something else already shows the picture (the tile's
 * disk thumbnail).
 */
@Composable
fun rememberHealedImage(
    item: MediaItem,
    provider: String,
    firstCandidates: List<String> = emptyList(),
    healGate: Boolean = true,
): HealedImageState {
    val baseCandidates = remember(item, provider, firstCandidates) {
        val chain = if (item.isLink) {
            item.linkPreviewCandidates(provider)
        } else {
            item.tileImageCandidates(provider)
        }
        (firstCandidates + chain)
            .map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct()
    }
    val state = remember(item.id, baseCandidates) {
        HealedImageState(item, baseCandidates)
    }
    val context = LocalContext.current
    val exhausted = state.exhausted
    val healAttempt = state.healAttempt

    // every stored candidate failed (or there never was one): heal.
    // A link re-scrapes its page for a fresh preview — including when
    // NO preview was ever stored, which the old failure-only trigger
    // never healed. Anything on TeraBox mints a fresh thumbnail (and,
    // for a still image, a fresh direct link). The refresher's own
    // claim + 7-day gate keep this to one scrape per item per session.
    LaunchedEffect(exhausted, healAttempt, healGate) {
        if (!exhausted || state.triedFresh || !healGate) return@LaunchedEffect
        val fsId = item.teraboxFsId
        val teraboxPath = item.teraboxPath
        if (item.isLink) {
            state.triedFresh = true
            state.refreshNote = "Refreshing preview…"
            // Plain fetch first, rendered page as the labelled second
            // method (1.0.65): a plain fetch sees a JS/login shell on
            // sites like Facebook, so the old heal-only-plain chain
            // gated those links as "no preview" forever. Manual
            // Retry (healAttempt > 0) forces past the session claim
            // and the 7-day gate — it really re-runs the chain.
            val result = runCatchingCancellable {
                ServiceLocator.linkPreviewRefresher.refresh(
                    item,
                    baseCandidates.firstOrNull().orEmpty(),
                    force = healAttempt > 0,
                    renderedScrape = { pageUrl ->
                        LinkMediaExtractor(context, ServiceLocator.http)
                            .scrapeRenderedPreview(pageUrl)
                    },
                )
            }.onFailure {
                Log.w("ImgVault", "link preview refresh failed for ${item.id}: ${it.message}")
            }.getOrNull()
            when (result) {
                is LinkPreviewRefreshResult.Updated -> {
                    Log.i(
                        "ImgVault",
                        "link preview healed for ${item.id} via ${result.method}",
                    )
                    state.refreshNote = null
                    state.freshCandidates = state.freshCandidates + result.url
                    state.candidateIndex = state.candidates.size - 1
                }
                is LinkPreviewRefreshResult.Gated -> state.refreshNote = result.reason
                is LinkPreviewRefreshResult.Failed -> state.refreshNote = result.reason
                is LinkPreviewRefreshResult.AlreadyGated ->
                    state.refreshNote =
                        "No preview image found last check — tap Retry to re-scrape now"
                is LinkPreviewRefreshResult.AlreadyClaimed ->
                    state.refreshNote = "Preview re-scrape already ran this session — tap Retry"
                null -> state.refreshNote = "Preview refresh crashed — tap Retry"
            }
        } else if (fsId.isNotEmpty() || teraboxPath.isNotEmpty()) {
            state.triedFresh = true
            // Mint with the REAL failure reason attached (1.0.63). The
            // old null-or-url mint collapsed a dead session, TeraBox's
            // security-verification gate (errno 4000023, stale jsToken)
            // and a gone file into one generic "TeraBox refresh
            // failed". A verify/login failure first runs the headless
            // WebView page-context refresh — the same one the upload
            // path runs — and retries the mint once: the session
            // cookie (ndus) is durable for days, only the jsToken
            // (~12h) is perishable, so this self-heals with no new
            // cookie and no login as long as the session is alive.
            // Tiles minting before the gallery-open refresh lands are
            // healed by this same retry instead of dying on the race.
            suspend fun mintOnce(): List<TeraBoxMintOutcome> {
                // Known path first — the exact filemetas-by-path mint
                // the working upload path makes. The heal used to
                // ignore the stored teraboxPath and depend on the
                // root listing containing the fs_id, so this tile
                // broke while uploads kept working (1.0.63).
                if (teraboxPath.isNotEmpty()) {
                    val byPath = ServiceLocator.teraBoxClient
                        .mintByPathDetailed(teraboxPath)
                    val pathFailure = byPath
                        .filterIsInstance<TeraBoxMintOutcome.Failed>()
                        .firstOrNull()
                    val pathMinted = byPath.any {
                        it is TeraBoxMintOutcome.Success
                    }
                    // stored path gone (renamed/moved on TeraBox):
                    // labelled second method — root-listing fs_id
                    // lookup, the fs_id being the stable id
                    if (!pathMinted && pathFailure?.errno == -9 &&
                        fsId.isNotEmpty()
                    ) {
                        Log.w(
                            "ImgVault",
                            "terabox heal: path $teraboxPath gone " +
                                "(errno -9) — second method: fs_id lookup",
                        )
                    } else {
                        if (item.isVideo) return listOf(byPath.first())
                        return byPath
                    }
                }
                val thumb = ServiceLocator.teraBoxClient
                    .resolveThumbnailDetailed(fsId)
                if (item.isVideo) return listOf(thumb)
                val direct = ServiceLocator.teraBoxClient
                    .resolveDlinkDetailed(fsId, item.title)
                return listOf(thumb, direct)
            }
            var outcomes = runCatchingCancellable { mintOnce() }.getOrElse {
                Log.w("ImgVault", "terabox heal mint threw", it)
                listOf(teraBoxMintCrashFailure(it))
            }
            val firstFailure = pickMintFailure(
                outcomes.filterIsInstance<TeraBoxMintOutcome.Failed>(),
            )
            val anyMinted = outcomes.any { it is TeraBoxMintOutcome.Success }
            if (!anyMinted && firstFailure != null &&
                (firstFailure.needsVerify || firstFailure.needsLogin)
            ) {
                Log.i(
                    "ImgVault",
                    "terabox heal: ${firstFailure.message} — " +
                        "refreshing page context and retrying once",
                )
                state.refreshNote = "Refreshing TeraBox session…"
                val refreshed = runCatchingCancellable {
                    ServiceLocator.teraBoxSessionRefresher.refresh(context)
                }.getOrDefault(false)
                if (refreshed) {
                    outcomes = runCatchingCancellable { mintOnce() }.getOrElse {
                        Log.w("ImgVault", "terabox heal mint threw after refresh", it)
                        listOf(teraBoxMintCrashFailure(it))
                    }
                }
            }
            val minted = outcomes
                .filterIsInstance<TeraBoxMintOutcome.Success>()
                .map { it.url }
                .filter { it.isNotEmpty() && it !in state.candidates }
            if (minted.isNotEmpty()) {
                Log.i("ImgVault", "terabox fresh image url for $fsId")
                state.refreshNote = null
                state.refreshNeedsLogin = false
                val before = state.candidates.size
                state.freshCandidates = state.freshCandidates + minted
                state.candidateIndex = before
            } else {
                val failure = pickMintFailure(
                    outcomes.filterIsInstance<TeraBoxMintOutcome.Failed>(),
                )
                Log.w(
                    "ImgVault",
                    "terabox image refresh failed for $fsId: ${failure?.message}",
                )
                state.refreshNote = failure?.message
                    ?: "TeraBox returned no fresh image url — tap Retry"
                state.refreshNeedsLogin = failure?.needsLogin == true ||
                    failure?.needsVerify == true
            }
        }
    }
    return state
}
