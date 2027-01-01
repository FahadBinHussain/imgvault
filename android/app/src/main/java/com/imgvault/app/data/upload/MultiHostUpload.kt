package com.imgvault.app.data.upload

import com.imgvault.app.data.model.hostLabel

/**
 * Multi-host upload accounting (parity #7) — pure logic.
 *
 * One queue row may now carry several picked destinations. The
 * extension treats partial success as first-class: the item is saved
 * when at least one host leg lands, and every leg that did not land
 * stays named (queue warning + the detail Missing row), never
 * silently dropped. Zero landed legs is a loud failure naming all.
 */

/** one host leg that did not land, with the exact reason */
data class HostLegFailure(
    val destination: UploadDestination,
    val reason: String,
) {
    val label: String get() = hostLabel(destination.hostKey)
    fun line(): String = "$label: $reason"
}

/** the destinations that can take [kind] vs the ones that cannot */
data class DestinationKindPartition(
    val eligible: List<UploadDestination>,
    val rejected: List<HostLegFailure>,
)

/**
 * Split a picked destination list by kind eligibility. A batch pick
 * (or a link pick made before extraction revealed the kind) can
 * name hosts that cannot take THIS file — those legs are rejected
 * here with the capability reason, the rest still upload.
 */
fun partitionDestinationsForKind(
    destinations: List<UploadDestination>,
    kind: UploadKind,
): DestinationKindPartition {
    val eligible = mutableListOf<UploadDestination>()
    val rejected = mutableListOf<HostLegFailure>()
    for (destination in destinations.distinct()) {
        val reason = unsupportedKindReason(destination, kind)
        if (reason == null) {
            eligible += destination
        } else {
            rejected += HostLegFailure(destination, reason)
        }
    }
    return DestinationKindPartition(eligible, rejected)
}

/** the settled result of one multi-host upload */
data class MultiHostUploadOutcome(
    val landed: List<UploadDestination>,
    val failures: List<HostLegFailure>,
    /**
     * a named fact about how the item landed that the queue result
     * must show (1.0.101: the gallery row already existed and was
     * updated in place) — a merge is never silent
     */
    val note: String = "",
    /** the gallery row the upload landed as (1.0.104 DONE verification) */
    val galleryId: String = "",
    /** the uploaded content hash (1.0.104 DONE verification) */
    val sha256: String = "",
) {
    /** partial success is success: one landed copy saves the item */
    val succeeded: Boolean get() = landed.isNotEmpty()

    /** the queue-row warning for a partial success ("" when clean) */
    val warningLine: String
        get() {
            val partial = if (failures.isEmpty()) {
                ""
            } else {
                "Saved to ${landed.joinToString(", ") { hostLabel(it.hostKey) }} · " +
                    "missing ${failures.joinToString("; ") { it.line() }}"
            }
            return listOf(note, partial).filter { it.isNotBlank() }
                .joinToString(" · ")
        }

    /** the loud failure when no leg landed */
    val failureLine: String
        get() = "No host copy landed — " +
            failures.joinToString("; ") { it.line() }
}

fun multiHostOutcome(
    landed: List<UploadDestination>,
    failures: List<HostLegFailure>,
    note: String = "",
    galleryId: String = "",
    sha256: String = "",
): MultiHostUploadOutcome = MultiHostUploadOutcome(
    landed = landed.distinct(),
    // a host that landed is never also reported missing
    failures = failures.filter { it.destination !in landed }
        .distinctBy { it.destination },
    note = note,
    galleryId = galleryId,
    sha256 = sha256,
)
