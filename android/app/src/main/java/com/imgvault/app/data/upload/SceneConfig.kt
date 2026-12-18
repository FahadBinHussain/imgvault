package com.imgvault.app.data.upload

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Scene config normalizer — a port of `nextgen-extension/src/utils/sceneConfig.js`
 * (`flattenSceneConfig`), which stays the source of truth. Worldlabs
 * shipped two json shapes: nested (raw dump: camera/scene/controls)
 * and flat (the imgvault upload format the scene viewer reads).
 * Flatten nested configs on upload so every stored config is one
 * shape. A config that does not parse returns null — the caller
 * names that loudly instead of storing garbage.
 */
fun flattenSceneConfigJson(configText: String): String? {
    val parsed = runCatching { Json.parseToJsonElement(configText).jsonObject }.getOrNull()
        ?: return null
    val nested = listOf("scene", "camera", "controls").any { parsed[it] is JsonObject }
    if (!nested) return parsed.toString()
    val cam = parsed["camera"] as? JsonObject ?: JsonObject(emptyMap())
    val scene = parsed["scene"] as? JsonObject ?: JsonObject(emptyMap())
    val controls = parsed["controls"] as? JsonObject ?: JsonObject(emptyMap())
    fun pickArr(value: JsonElement?, fallback: List<Double>): JsonArray =
        if (value is JsonArray && value.size == 3) value
        else JsonArray(fallback.map { JsonPrimitive(it) })
    fun num(value: JsonElement?): Double? =
        (value as? JsonPrimitive)?.doubleOrNull
    val camPosition = cam["position"] as? JsonArray
    fun numElement(value: Double?): JsonElement =
        value?.let { JsonPrimitive(it) } ?: JsonNull
    val flattened = buildJsonObject {
        put("position", pickArr(scene["position"], listOf(0.0, 0.0, 0.0)))
        put("rotation", pickArr(scene["rotation"], listOf(0.0, 0.0, 0.0)))
        put("offset", pickArr(scene["offset"], listOf(0.0, 0.0, 0.0)))
        put(
            "cameraRadius",
            numElement(num(controls["camera_radius"]) ?: num(camPosition?.getOrNull(2))),
        )
        put("radius", numElement(num(controls["orbit_radius"])))
        put("duration", numElement(num(controls["duration"])))
    }
    return flattened.toString()
}
