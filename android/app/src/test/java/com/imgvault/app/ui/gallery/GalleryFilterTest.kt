package com.imgvault.app.ui.gallery

import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.ui.gallery.GalleryFilter.matchesQuery
import com.imgvault.app.ui.gallery.GalleryFilter.mediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pins the gallery's search, sort, kind and collection rules
 * ([GalleryFilter]) — the extension's `GalleryPage.jsx` behaviour, ported.
 * Pure logic, no database, no ViewModel: the ViewModel reads from
 * `ServiceLocator` and cannot be built in a JVM test.
 */
class GalleryFilterTest {

    private fun item(
        id: String = "1",
        kind: String = "",
        isVideo: Boolean = false,
        isLink: Boolean = false,
        pageTitle: String = "",
        description: String = "",
        tags: List<String> = emptyList(),
        collectionId: String? = null,
        internalAddedTimestamp: String = "",
        creationDate: String = "",
        sourceImageUrl: String = "",
        sourcePageUrl: String = "",
        fileName: String = "",
        fileSize: Long? = null,
        fileType: String = "",
        duration: String = "",
        filemoonWatchUrl: String = "",
        linkUrl: String = "",
        linkUrlCanonical: String = "",
        spzUrl: String = "",
    ) = MediaItem(
        id = id,
        kind = kind,
        isVideo = isVideo,
        isLink = isLink,
        pageTitle = pageTitle,
        description = description,
        tags = tags,
        collectionId = collectionId,
        internalAddedTimestamp = internalAddedTimestamp,
        creationDate = creationDate,
        sourceImageUrl = sourceImageUrl,
        sourcePageUrl = sourcePageUrl,
        fileName = fileName,
        fileSize = fileSize,
        fileType = fileType,
        duration = duration,
        filemoonWatchUrl = filemoonWatchUrl,
        linkUrl = linkUrl,
        linkUrlCanonical = linkUrlCanonical,
        spzUrl = spzUrl,
    )

    private fun ids(items: List<MediaItem>): List<String> = items.map { it.id }

    // ------------------------------------------------------------------
    // search — the extension's fields plus the row's own fileName and
    // linkUrlCanonical (GalleryPage.jsx:920-932)
    // ------------------------------------------------------------------

    @Test
    fun `search matches the page title`() {
        assertTrue(item(pageTitle = "Sunset over Dhaka").matchesQuery("dhaka"))
    }

    @Test
    fun `search matches the description`() {
        assertTrue(item(description = "taken at the riverside").matchesQuery("riverside"))
    }

    @Test
    fun `search matches a tag`() {
        assertTrue(item(tags = listOf("travel", "bangladesh")).matchesQuery("bangla"))
    }

    @Test
    fun `search matches the source image url`() {
        assertTrue(
            item(sourceImageUrl = "https://cdn.example.com/photos/sunset.jpg")
                .matchesQuery("cdn.example.com"),
        )
    }

    @Test
    fun `search matches the source page url`() {
        assertTrue(
            item(sourcePageUrl = "https://news.example.com/story/123")
                .matchesQuery("news.example.com/story"),
        )
    }

    @Test
    fun `search matches the link url`() {
        assertTrue(item(linkUrl = "https://youtu.be/abc123").matchesQuery("youtu.be/abc123"))
    }

    @Test
    fun `search matches the canonical link url`() {
        assertTrue(
            item(linkUrlCanonical = "https://example.com/canonical-post")
                .matchesQuery("canonical-post"),
        )
    }

    @Test
    fun `search matches the file name`() {
        assertTrue(item(fileName = "img_1_1759412896130.jpg").matchesQuery("1759412896130"))
    }

    @Test
    fun `search is case-insensitive`() {
        assertTrue(item(pageTitle = "Sunset").matchesQuery("SUNSET"))
    }

    @Test
    fun `search finds nothing unrelated`() {
        assertFalse(item(pageTitle = "Sunset", description = "beach").matchesQuery("mountain"))
    }

    @Test
    fun `a blank search matches everything`() {
        assertTrue(item(pageTitle = "Sunset").matchesQuery("   "))
    }

    // ------------------------------------------------------------------
    // sort — all 7 modes, same keys as the extension
    // ------------------------------------------------------------------

    @Test
    fun `newest sorts by added date descending`() {
        val items = listOf(
            item(id = "old", internalAddedTimestamp = "2026-01-01T00:00:00Z"),
            item(id = "new", internalAddedTimestamp = "2026-12-01T00:00:00Z"),
            item(id = "mid", internalAddedTimestamp = "2026-06-01T00:00:00Z"),
        )
        assertEquals(
            listOf("new", "mid", "old"),
            ids(GalleryFilter.sortMediaItems(items, AppSettings.SORT_NEWEST)),
        )
    }

    @Test
    fun `oldest sorts by added date ascending`() {
        val items = listOf(
            item(id = "new", internalAddedTimestamp = "2026-12-01T00:00:00Z"),
            item(id = "old", internalAddedTimestamp = "2026-01-01T00:00:00Z"),
        )
        assertEquals(
            listOf("old", "new"),
            ids(GalleryFilter.sortMediaItems(items, AppSettings.SORT_OLDEST)),
        )
    }

    @Test
    fun `a missing added timestamp falls back to the creation date`() {
        val items = listOf(
            item(id = "a", internalAddedTimestamp = "", creationDate = "2026-01-01T00:00:00Z"),
            item(id = "b", internalAddedTimestamp = "2026-06-01T00:00:00Z"),
        )
        assertEquals(
            listOf("b", "a"),
            ids(GalleryFilter.sortMediaItems(items, AppSettings.SORT_NEWEST)),
        )
    }

    @Test
    fun `title a-z sorts case-insensitively`() {
        val items = listOf(
            item(id = "b", pageTitle = "banana"),
            item(id = "a", pageTitle = "Apple"),
            item(id = "c", pageTitle = "cherry"),
        )
        assertEquals(
            listOf("a", "b", "c"),
            ids(GalleryFilter.sortMediaItems(items, AppSettings.SORT_TITLE_ASC)),
        )
    }

    @Test
    fun `title z-a is the reverse of a-z`() {
        val items = listOf(
            item(id = "b", pageTitle = "banana"),
            item(id = "a", pageTitle = "Apple"),
            item(id = "c", pageTitle = "cherry"),
        )
        assertEquals(
            listOf("c", "b", "a"),
            ids(GalleryFilter.sortMediaItems(items, AppSettings.SORT_TITLE_DESC)),
        )
    }

    @Test
    fun `title sort falls back through file name link url and source page url`() {
        val items = listOf(
            item(id = "title", pageTitle = "Banana"),
            item(id = "link", linkUrl = "https://zebra.example/post"),
            item(id = "file", fileName = "apple.jpg"),
            item(id = "page", sourcePageUrl = "https://mango.example/page"),
        )
        assertEquals(
            listOf("file", "title", "page", "link"),
            ids(GalleryFilter.sortMediaItems(items, AppSettings.SORT_TITLE_ASC)),
        )
    }

    @Test
    fun `largest sorts by file size descending`() {
        val items = listOf(
            item(id = "small", fileSize = 10L),
            item(id = "big", fileSize = 900L),
            item(id = "mid", fileSize = 100L),
        )
        assertEquals(
            listOf("big", "mid", "small"),
            ids(GalleryFilter.sortMediaItems(items, AppSettings.SORT_SIZE_DESC)),
        )
    }

    @Test
    fun `smallest sorts by file size ascending and a missing size counts as zero`() {
        val items = listOf(
            item(id = "big", fileSize = 900L),
            item(id = "unknown", fileSize = null),
            item(id = "small", fileSize = 10L),
        )
        assertEquals(
            listOf("unknown", "small", "big"),
            ids(GalleryFilter.sortMediaItems(items, AppSettings.SORT_SIZE_ASC)),
        )
    }

    @Test
    fun `media type sorts image video audio link scene in that order`() {
        val items = listOf(
            item(id = "scene", kind = "scene"),
            item(id = "link", kind = "link"),
            item(id = "audio", kind = "audio"),
            item(id = "video", kind = "video"),
            item(id = "image", kind = "image"),
        )
        assertEquals(
            listOf("image", "video", "audio", "link", "scene"),
            ids(GalleryFilter.sortMediaItems(items, AppSettings.SORT_KIND)),
        )
    }

    @Test
    fun `equal sort keys keep their input order`() {
        val items = listOf(
            item(id = "first", internalAddedTimestamp = "2026-06-01T00:00:00Z"),
            item(id = "second", internalAddedTimestamp = "2026-06-01T00:00:00Z"),
            item(id = "third", internalAddedTimestamp = "2026-06-01T00:00:00Z"),
        )
        assertEquals(
            listOf("first", "second", "third"),
            ids(GalleryFilter.sortMediaItems(items, AppSettings.SORT_NEWEST)),
        )
    }

    @Test
    fun `an unknown sort mode sorts as newest`() {
        val items = listOf(
            item(id = "old", internalAddedTimestamp = "2026-01-01T00:00:00Z"),
            item(id = "new", internalAddedTimestamp = "2026-12-01T00:00:00Z"),
        )
        assertEquals(
            listOf("new", "old"),
            ids(GalleryFilter.sortMediaItems(items, "no-such-mode")),
        )
    }

    @Test
    fun `the legacy title value sorts as title a-z`() {
        val items = listOf(
            item(id = "b", pageTitle = "banana"),
            item(id = "a", pageTitle = "Apple"),
        )
        assertEquals(
            listOf("a", "b"),
            ids(GalleryFilter.sortMediaItems(items, AppSettings.SORT_TITLE)),
        )
    }

    // ------------------------------------------------------------------
    // kind — getMediaItemKind, audio before video
    // ------------------------------------------------------------------

    @Test
    fun `an explicit audio kind with video host links is still audio`() {
        assertEquals(
            "audio",
            item(kind = "audio", filemoonWatchUrl = "https://filemoon.sx/e/abc").mediaKind(),
        )
    }

    @Test
    fun `an explicit video kind with an image mime and no video links is an image`() {
        assertEquals("image", item(kind = "video", fileType = "image/png").mediaKind())
    }

    @Test
    fun `a link url alone makes a link`() {
        assertEquals("link", item(linkUrl = "https://example.com/post").mediaKind())
    }

    @Test
    fun `an spz url makes a scene`() {
        assertEquals("scene", item(spzUrl = "https://cdn.example.com/scene.spz").mediaKind())
    }

    @Test
    fun `a 3d file extension makes a scene`() {
        assertEquals("scene", item(fileName = "model.glb").mediaKind())
    }

    @Test
    fun `an audio mime makes audio`() {
        assertEquals("audio", item(fileType = "audio/mpeg").mediaKind())
    }

    @Test
    fun `the video flag makes a video`() {
        assertEquals("video", item(isVideo = true).mediaKind())
    }

    @Test
    fun `a video host link makes a video`() {
        assertEquals(
            "video",
            item(filemoonWatchUrl = "https://filemoon.sx/e/abc").mediaKind(),
        )
    }

    @Test
    fun `a bare item defaults to image`() {
        assertEquals("image", item(pageTitle = "photo").mediaKind())
    }

    // ------------------------------------------------------------------
    // kind counts — over the searched set, before the kind filter
    // ------------------------------------------------------------------

    @Test
    fun `kind counts count every kind and the all total`() {
        val items = listOf(
            item(id = "i1", kind = "image"),
            item(id = "i2", kind = "image"),
            item(id = "v1", kind = "video"),
            item(id = "l1", kind = "link"),
        )
        val counts = GalleryFilter.kindCounts(items)
        assertEquals(4, counts["all"])
        assertEquals(2, counts["image"])
        assertEquals(1, counts["video"])
        assertEquals(0, counts["audio"])
        assertEquals(1, counts["link"])
        assertEquals(0, counts["scene"])
    }

    // ------------------------------------------------------------------
    // collection — scope first, everything else inside it
    // ------------------------------------------------------------------

    @Test
    fun `a collection filter shows only that collection`() {
        val items = listOf(
            item(id = "a", collectionId = "collection_1"),
            item(id = "b", collectionId = "collection_2"),
            item(id = "c", collectionId = "collection_1"),
        )
        assertEquals(
            listOf("a", "c"),
            ids(
                GalleryFilter.applyFilters(
                    items,
                    query = "",
                    sortOrder = AppSettings.SORT_NEWEST,
                    mediaFilter = GalleryFilter.MEDIA_FILTER_ALL,
                    collectionId = "collection_1",
                ),
            ),
        )
    }

    @Test
    fun `items with no collection are excluded by a collection filter`() {
        val items = listOf(
            item(id = "a", collectionId = "collection_1"),
            item(id = "b", collectionId = null),
        )
        assertEquals(
            listOf("a"),
            ids(
                GalleryFilter.applyFilters(
                    items,
                    query = "",
                    sortOrder = AppSettings.SORT_NEWEST,
                    mediaFilter = GalleryFilter.MEDIA_FILTER_ALL,
                    collectionId = "collection_1",
                ),
            ),
        )
    }

    @Test
    fun `no collection filter shows every item`() {
        val items = listOf(
            item(id = "a", collectionId = "collection_1"),
            item(id = "b", collectionId = null),
        )
        assertEquals(
            2,
            GalleryFilter.applyFilters(
                items,
                query = "",
                sortOrder = AppSettings.SORT_NEWEST,
                mediaFilter = GalleryFilter.MEDIA_FILTER_ALL,
                collectionId = null,
            ).size,
        )
    }

    // ------------------------------------------------------------------
    // the whole pipeline together
    // ------------------------------------------------------------------

    @Test
    fun `collection plus search plus kind plus sort compose`() {
        val items = listOf(
            item(
                id = "cat-video",
                kind = "video",
                pageTitle = "cat video",
                collectionId = "collection_1",
                internalAddedTimestamp = "2026-06-01T00:00:00Z",
            ),
            item(
                id = "cat-photo",
                kind = "image",
                pageTitle = "cat photo",
                collectionId = "collection_1",
                internalAddedTimestamp = "2026-06-02T00:00:00Z",
            ),
            item(
                id = "other-cat-video",
                kind = "video",
                pageTitle = "cat video",
                collectionId = "collection_2",
                internalAddedTimestamp = "2026-06-03T00:00:00Z",
            ),
        )
        assertEquals(
            listOf("cat-video"),
            ids(
                GalleryFilter.applyFilters(
                    items,
                    query = "cat",
                    sortOrder = AppSettings.SORT_NEWEST,
                    mediaFilter = "video",
                    collectionId = "collection_1",
                ),
            ),
        )
    }

    @Test
    fun `an unknown media filter fails loudly instead of showing everything`() {
        try {
            GalleryFilter.applyFilters(
                listOf(item()),
                query = "",
                sortOrder = AppSettings.SORT_NEWEST,
                mediaFilter = "no-such-kind",
                collectionId = null,
            )
            fail("an unknown media filter must throw")
        } catch (error: IllegalArgumentException) {
            assertEquals("unknown media filter: no-such-kind", error.message)
        }
    }

    // ------------------------------------------------------------------
    // tags (parity #22) — exact-tag scope + the derived tag list
    // ------------------------------------------------------------------

    @Test
    fun `a tag filter shows only items carrying that exact tag`() {
        val items = listOf(
            item(id = "a", tags = listOf("cat")),
            item(id = "b", tags = listOf("category")),
            item(id = "c", tags = listOf("dog", "Cat")),
            item(id = "d"),
        )
        // exact, not substring: "cat" must not pull in "category";
        // case does not matter
        assertEquals(
            listOf("a", "c"),
            ids(
                GalleryFilter.applyFilters(
                    items,
                    query = "",
                    sortOrder = AppSettings.SORT_NEWEST,
                    mediaFilter = GalleryFilter.MEDIA_FILTER_ALL,
                    collectionId = null,
                    tag = "cat",
                ),
            ),
        )
    }

    @Test
    fun `tag and collection scopes combine`() {
        val items = listOf(
            item(id = "a", tags = listOf("cat"), collectionId = "collection_1"),
            item(id = "b", tags = listOf("cat"), collectionId = "collection_2"),
            item(id = "c", tags = listOf("dog"), collectionId = "collection_1"),
        )
        assertEquals(
            listOf("a"),
            ids(
                GalleryFilter.applyFilters(
                    items,
                    query = "",
                    sortOrder = AppSettings.SORT_NEWEST,
                    mediaFilter = GalleryFilter.MEDIA_FILTER_ALL,
                    collectionId = "collection_1",
                    tag = "cat",
                ),
            ),
        )
    }

    @Test
    fun `no tag filter shows every item`() {
        val items = listOf(item(id = "a", tags = listOf("cat")), item(id = "b"))
        assertEquals(
            listOf("a", "b"),
            ids(
                GalleryFilter.applyFilters(
                    items,
                    query = "",
                    sortOrder = AppSettings.SORT_NEWEST,
                    mediaFilter = GalleryFilter.MEDIA_FILTER_ALL,
                    collectionId = null,
                    tag = null,
                ),
            ),
        )
    }

    @Test
    fun `tag counts derive from real items most-used first`() {
        val counts = GalleryFilter.tagCounts(
            listOf(
                item(id = "a", tags = listOf("cat", "dhaka")),
                item(id = "b", tags = listOf("Cat")),
                item(id = "c", tags = listOf("dhaka", "cat", "cat")),
                item(id = "d"),
            ),
        )
        // case variants are one row (first-seen casing), an item
        // counts once per tag, most-used first
        assertEquals(
            listOf(
                GalleryFilter.TagCount("cat", 3),
                GalleryFilter.TagCount("dhaka", 2),
            ),
            counts,
        )
    }

    @Test
    fun `tag counts are empty when nothing is tagged`() {
        assertEquals(
            emptyList<GalleryFilter.TagCount>(),
            GalleryFilter.tagCounts(listOf(item(id = "a"), item(id = "b", tags = listOf(" ")))),
        )
    }

    @Test
    fun `search still matches tags`() {
        // the extension's searchable-tags leg, already shipped —
        // pinned so the tag scope never replaces it
        assertTrue(item(tags = listOf("riverside")).matchesQuery("river"))
    }

    @Test
    fun `a mis-kinded mp3 row heals to audio on read`() {
        // pre-1.0.69 Android inserted yt-dlp audio as kind image,
        // file_type mp3, no isAudio — the Audio chip must match it
        assertEquals(
            "audio",
            item(kind = "image", fileType = "mp3", fileName = "song.mp3").mediaKind(),
        )
        assertEquals(
            "audio",
            item(kind = "image", fileName = "song.m4a").mediaKind(),
        )
        // a picture with an image mime stays an image
        assertEquals(
            "image",
            item(kind = "image", fileType = "image/png", fileName = "song.mp3.png").mediaKind(),
        )
        // a real video named like a song stays a video
        assertEquals(
            "video",
            item(kind = "video", isVideo = true, fileName = "song.mp3").mediaKind(),
        )
    }
}
