package com.v2ray.ang.omni.panel

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/** Small Gson accessors with org.json-like defaults, for panel payloads. */
internal fun JsonObject?.str(name: String, fallback: String = ""): String {
    val value = this?.get(name)?.takeIf { it.isJsonPrimitive } ?: return fallback
    return runCatching { value.asString }.getOrDefault(fallback)
}

internal fun JsonObject?.int(name: String, fallback: Int = 0): Int {
    val value = this?.get(name)?.takeIf { it.isJsonPrimitive } ?: return fallback
    return runCatching { value.asInt }.getOrDefault(fallback)
}

internal fun JsonObject?.long(name: String, fallback: Long = 0L): Long {
    val value = this?.get(name)?.takeIf { it.isJsonPrimitive } ?: return fallback
    return runCatching { value.asLong }.getOrDefault(fallback)
}

internal fun JsonObject?.double(name: String, fallback: Double = 0.0): Double {
    val value = this?.get(name)?.takeIf { it.isJsonPrimitive } ?: return fallback
    return runCatching { value.asDouble }.getOrDefault(fallback)
}

internal fun JsonObject?.bool(name: String, fallback: Boolean = false): Boolean {
    val value = this?.get(name)?.takeIf { it.isJsonPrimitive } ?: return fallback
    return runCatching { value.asBoolean }.getOrDefault(fallback)
}

internal fun JsonObject?.obj(name: String): JsonObject? =
    this?.get(name)?.takeIf { it.isJsonObject }?.asJsonObject

internal fun JsonObject?.arr(name: String): JsonArray? =
    this?.get(name)?.takeIf { it.isJsonArray }?.asJsonArray

internal fun JsonArray?.objAt(index: Int): JsonObject? =
    this?.get(index)?.takeIf { it.isJsonObject }?.asJsonObject

internal fun JsonArray?.strAt(index: Int): String {
    val value = this?.get(index)?.takeIf { it.isJsonPrimitive } ?: return ""
    return runCatching { value.asString }.getOrDefault("")
}

internal fun parseJsonObject(text: String): JsonObject? =
    runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()

internal fun JsonElement?.asObjectOrNull(): JsonObject? =
    this?.takeIf { it.isJsonObject }?.asJsonObject

internal fun JsonElement?.asArrayOrNull(): JsonArray? =
    this?.takeIf { it.isJsonArray }?.asJsonArray

internal fun jsonArrayOfStrings(values: List<String>): JsonArray =
    JsonArray().apply { values.forEach { add(it) } }

/** Chainable put, mirroring the shape panel payloads are built in. */
internal fun JsonObject.put(name: String, value: Any?): JsonObject {
    when (value) {
        null -> add(name, com.google.gson.JsonNull.INSTANCE)
        is JsonElement -> add(name, value)
        is String -> addProperty(name, value)
        is Number -> addProperty(name, value)
        is Boolean -> addProperty(name, value)
        else -> addProperty(name, value.toString())
    }
    return this
}

internal fun JsonArray.put(value: Any?): JsonArray {
    when (value) {
        null -> add(com.google.gson.JsonNull.INSTANCE)
        is JsonElement -> add(value)
        is String -> add(value)
        is Number -> add(value)
        is Boolean -> add(value)
        else -> add(value.toString())
    }
    return this
}
