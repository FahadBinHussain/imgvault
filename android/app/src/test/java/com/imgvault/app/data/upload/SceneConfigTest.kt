package com.imgvault.app.data.upload

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the scene config flatten port (extension sceneConfig.js). */
class SceneConfigTest {

    @Test
    fun `nested worldlabs config flattens to the viewer shape`() {
        val flat = flattenSceneConfigJson(
            """
            {"camera":{"position":[1,2,3]},
             "scene":{"position":[0.1,0.2,0.3],"rotation":[0,0,0],"offset":[1,1,1]},
             "controls":{"camera_radius":4.5,"orbit_radius":9,"duration":12}}
            """.trimIndent(),
        )
        val obj = Json.parseToJsonElement(flat!!).jsonObject
        assertEquals(3, obj["position"]!!.jsonArray.size)
        assertEquals(4.5, obj["cameraRadius"]!!.jsonPrimitive.content.toDouble(), 0.0)
        assertEquals(9.0, obj["radius"]!!.jsonPrimitive.content.toDouble(), 0.0)
        assertEquals(12.0, obj["duration"]!!.jsonPrimitive.content.toDouble(), 0.0)
    }

    @Test
    fun `flat config passes through`() {
        val flat = flattenSceneConfigJson("""{"position":[0,0,0],"radius":2}""")
        assertTrue(flat!!.contains("\"radius\":2"))
    }

    @Test
    fun `invalid json is null, never garbage`() {
        assertNull(flattenSceneConfigJson("not json"))
        assertNull(flattenSceneConfigJson("[1,2]"))
    }
}
