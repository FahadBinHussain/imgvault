package com.imgvault.app.core.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the settings cloud-sync decision — the pure half of
 * [SettingsSync]. No Neon, no Android: every branch of
 * [planSettingsSync] plus the baseline encoding, which must hold
 * hashes only and never a secret value.
 */
class SettingsSyncTest {

    private fun local(
        imgbb: String = "",
        pixvid: String = "",
        filemoon: String = "",
        udrop1: String = "",
        udrop2: String = "",
        tgToken: String = "",
        tgChannel: String = "",
        gallery: String = "imgbb",
        video: String = "filemoon",
        threeD: String = "udrop",
    ) = CloudSettings(
        pixvidApiKey = pixvid,
        imgbbApiKey = imgbb,
        filemoonApiKey = filemoon,
        udropKey1 = udrop1,
        udropKey2 = udrop2,
        telegramBotToken = tgToken,
        telegramChannel = tgChannel,
        defaultGallerySource = gallery,
        defaultVideoSource = video,
        default3DSource = threeD,
    )

    private fun cloud(
        imgbb: String = "",
        pixvid: String = "",
        filemoon: String = "",
        udrop1: String = "",
        udrop2: String = "",
        tgToken: String = "",
        tgChannel: String = "",
        gallery: String = "imgbb",
        video: String = "filemoon",
        threeD: String = "udrop",
        updatedAt: String = "2026-12-04T10:00:00Z",
    ) = local(imgbb, pixvid, filemoon, udrop1, udrop2, tgToken, tgChannel, gallery, video, threeD)
        .copy(updatedAt = updatedAt)

    private fun baselineFor(localSettings: CloudSettings, cloudSettings: CloudSettings) =
        SyncBaseline(
            localHashes = snapshotHashes(localSettings),
            cloudHashes = snapshotHashes(cloudSettings),
            cloudUpdatedAt = cloudSettings.updatedAt,
        )

    // --- no cloud row yet ---

    @Test
    fun `no cloud row pushes the local snapshot`() {
        val mine = local(imgbb = "k1")
        val plan = planSettingsSync(mine, null, null)
        assertTrue(plan is SettingsSyncPlan.Push)
        assertEquals(mine, (plan as SettingsSyncPlan.Push).local)
    }

    // --- first sync: fill-empty merge ---

    @Test
    fun `first sync with both sides empty merges to the defaults`() {
        val plan = planSettingsSync(local(), cloud(), null)
        assertTrue(plan is SettingsSyncPlan.Merge)
        val merged = (plan as SettingsSyncPlan.Merge).merged
        assertEquals("imgbb", merged.defaultGallerySource)
        assertEquals("filemoon", merged.defaultVideoSource)
        assertEquals("udrop", merged.default3DSource)
    }

    @Test
    fun `first sync takes the local key when the cloud is blank`() {
        val plan = planSettingsSync(local(imgbb = "mine"), cloud(), null)
        assertTrue(plan is SettingsSyncPlan.Merge)
        assertEquals("mine", (plan as SettingsSyncPlan.Merge).merged.imgbbApiKey)
    }

    @Test
    fun `first sync takes the cloud key when the local side is blank`() {
        val plan = planSettingsSync(local(), cloud(imgbb = "cloud"), null)
        assertTrue(plan is SettingsSyncPlan.Merge)
        assertEquals("cloud", (plan as SettingsSyncPlan.Merge).merged.imgbbApiKey)
    }

    @Test
    fun `first sync conflicts when both sides set the same key differently`() {
        val plan = planSettingsSync(local(imgbb = "mine"), cloud(imgbb = "cloud"), null)
        assertTrue(plan is SettingsSyncPlan.Conflict)
        assertEquals(listOf("imgbbApiKey"), (plan as SettingsSyncPlan.Conflict).fields)
    }

    @Test
    fun `first sync does not conflict on the same key on both sides`() {
        val plan = planSettingsSync(local(imgbb = "same"), cloud(imgbb = "same"), null)
        assertTrue(plan is SettingsSyncPlan.Merge)
        assertEquals("same", (plan as SettingsSyncPlan.Merge).merged.imgbbApiKey)
    }

    @Test
    fun `first sync treats a bare schema default as unset, not a choice`() {
        // the phone never chose a video host (still the filemoon
        // default); the extension chose terabox — the real choice wins.
        val plan = planSettingsSync(local(video = "filemoon"), cloud(video = "terabox"), null)
        assertTrue(plan is SettingsSyncPlan.Merge)
        assertEquals("terabox", (plan as SettingsSyncPlan.Merge).merged.defaultVideoSource)
        // and the other way round: the phone chose, the cloud is default.
        val flipped = planSettingsSync(local(video = "terabox"), cloud(video = "filemoon"), null)
        assertTrue(flipped is SettingsSyncPlan.Merge)
        assertEquals("terabox", (flipped as SettingsSyncPlan.Merge).merged.defaultVideoSource)
    }

    @Test
    fun `first sync conflicts when both sides made a different real choice`() {
        val plan = planSettingsSync(local(video = "terabox"), cloud(video = "udrop"), null)
        assertTrue(plan is SettingsSyncPlan.Conflict)
        assertEquals(listOf("defaultVideoSource"), (plan as SettingsSyncPlan.Conflict).fields)
    }

    // --- with a baseline ---

    @Test
    fun `nothing changed since the baseline is up to date`() {
        val mine = local(imgbb = "k1")
        val theirs = cloud(imgbb = "k1")
        assertTrue(planSettingsSync(mine, theirs, baselineFor(mine, theirs)) is SettingsSyncPlan.UpToDate)
    }

    @Test
    fun `only the cloud changed pulls`() {
        val mine = local(imgbb = "k1")
        val before = cloud(imgbb = "k1")
        val after = cloud(imgbb = "k2")
        val plan = planSettingsSync(mine, after, baselineFor(mine, before))
        assertTrue(plan is SettingsSyncPlan.Pull)
        assertEquals("k2", (plan as SettingsSyncPlan.Pull).cloud.imgbbApiKey)
    }

    @Test
    fun `only the phone changed pushes`() {
        val before = local(imgbb = "k1")
        val mine = local(imgbb = "k2")
        val theirs = cloud(imgbb = "k1")
        val plan = planSettingsSync(mine, theirs, baselineFor(before, theirs))
        assertTrue(plan is SettingsSyncPlan.Push)
        assertEquals("k2", (plan as SettingsSyncPlan.Push).local.imgbbApiKey)
    }

    @Test
    fun `both sides changed the same field conflicts naming exactly that field`() {
        val before = local(imgbb = "k1")
        val mine = local(imgbb = "mine")
        val theirs = cloud(imgbb = "theirs")
        val plan = planSettingsSync(mine, theirs, baselineFor(before, cloud(imgbb = "k1")))
        assertTrue(plan is SettingsSyncPlan.Conflict)
        assertEquals(listOf("imgbbApiKey"), (plan as SettingsSyncPlan.Conflict).fields)
    }

    @Test
    fun `both sides changed different fields conflicts naming only the both-touched one`() {
        // phone changed the imgbb key, cloud changed the pixvid key,
        // and BOTH changed the telegram token — only the token conflicts.
        val beforeLocal = local(imgbb = "k1", pixvid = "p1", tgToken = "t1")
        val beforeCloud = cloud(imgbb = "k1", pixvid = "p1", tgToken = "t1")
        val mine = local(imgbb = "mine-new", pixvid = "p1", tgToken = "mine-t")
        val theirs = cloud(imgbb = "k1", pixvid = "cloud-new", tgToken = "cloud-t")
        val plan = planSettingsSync(mine, theirs, baselineFor(beforeLocal, beforeCloud))
        assertTrue(plan is SettingsSyncPlan.Conflict)
        assertEquals(listOf("telegramBotToken"), (plan as SettingsSyncPlan.Conflict).fields)
    }

    // --- baseline encoding ---

    @Test
    fun `baseline round-trips through its encoding`() {
        val baseline = baselineFor(local(imgbb = "k1"), cloud(imgbb = "k1"))
        val decoded = SyncBaseline.decode(SyncBaseline.encode(baseline))
        assertEquals(baseline, decoded)
    }

    @Test
    fun `baseline decoding rejects garbage`() {
        assertNull(SyncBaseline.decode(null))
        assertNull(SyncBaseline.decode(""))
        assertNull(SyncBaseline.decode("not-a-baseline"))
        assertNull(SyncBaseline.decode("imgbbApiKey=only-one-part"))
    }

    @Test
    fun `the encoded baseline never contains a secret value`() {
        val secret = "imgbb-live-key-abc123"
        val baseline = baselineFor(local(imgbb = secret), cloud(imgbb = secret))
        val encoded = SyncBaseline.encode(baseline)
        assertFalse(encoded.contains(secret))
        // and the hash still distinguishes the value
        assertNotEquals(
            snapshotHashes(local(imgbb = secret))["imgbbApiKey"],
            snapshotHashes(local(imgbb = "other"))["imgbbApiKey"],
        )
    }

    @Test
    fun `equal values hash equal, different values hash different`() {
        assertEquals(hashFieldValue("k1"), hashFieldValue("k1"))
        assertNotEquals(hashFieldValue("k1"), hashFieldValue("k2"))
        assertNotEquals(hashFieldValue(""), hashFieldValue("k1"))
    }

    @Test
    fun `fill-empty pulls the telegram token into a blank phone`() {
        val (merged, filled) = fillEmptySnapshot(
            local(),
            cloud(tgToken = "tg-token", tgChannel = "@chan", imgbb = "imgbb-key"),
        )
        assertEquals("tg-token", merged.telegramBotToken)
        assertEquals("@chan", merged.telegramChannel)
        assertEquals("imgbb-key", merged.imgbbApiKey)
        assertEquals(listOf("imgbbApiKey", "telegramBotToken", "telegramChannel"), filled)
    }

    @Test
    fun `fill-empty never overwrites a set field and fills nothing from a blank cloud`() {
        val (merged, filled) = fillEmptySnapshot(
            local(tgToken = "mine", imgbb = "mine-too"),
            cloud(tgToken = "cloud", imgbb = ""),
        )
        assertEquals("mine", merged.telegramBotToken)
        assertEquals("mine-too", merged.imgbbApiKey)
        assertTrue(filled.isEmpty())
    }

    @Test
    fun `the 3d default is udrop, the catalog default`() {
        assertEquals("udrop", AppSettings.DEFAULT_3D_SOURCE)
        assertEquals("udrop", AppSettings().default3DSource)
        assertEquals("udrop", CloudSettings().default3DSource)
    }
}
