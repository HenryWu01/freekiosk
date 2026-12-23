package com.freekiosk

import android.util.Log
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Normalizes a multi-app home screen appearance payload arriving over ADB
 * (`--es multi_app_appearance '{...}'` or inside `--es config`) into the JSON
 * shape stored under `@kiosk_multi_app_appearance` (see `src/types/multiAppAppearance.ts`).
 *
 * Validation rules mirror `normalizeMultiAppAppearance` in TypeScript:
 * - `backgroundColor`: 6-digit hex color `#RRGGBB` (trimmed); defaults to `#2b7fff`
 * - `title`: string truncated to 100 characters (blank `""` allowed); defaults to `"FreeKiosk"`
 * - `logoUri`: string starting with `file://`; defaults to `""`
 * - `showTitle`: boolean; defaults to `true`
 * - `showLogo`: boolean; defaults to `true`
 */
object MultiAppAppearanceConfig {
    private const val TAG = "FreeKiosk-ADB"

    const val ADB_KEY = "multi_app_appearance"
    const val STORAGE_KEY = "@kiosk_multi_app_appearance"

    const val DEFAULT_BACKGROUND_COLOR = "#2b7fff"
    const val DEFAULT_TITLE = "FreeKiosk"
    const val DEFAULT_LOGO_URI = ""
    const val DEFAULT_SHOW_TITLE = true
    const val DEFAULT_SHOW_LOGO = true
    const val MAX_TITLE_LENGTH = 100

    private val HEX_COLOR_REGEX = Regex("^#[0-9a-fA-F]{6}$")

    fun isHexColor(value: String): Boolean = HEX_COLOR_REGEX.matches(value.trim())

    /**
     * Parses a JSON object string and returns its normalized JSON string,
     * or `null` if [jsonStr] is not a valid JSON object.
     */
    fun normalizeJson(jsonStr: String): String? {
        val trimmed = jsonStr.trim()
        if (trimmed.isEmpty()) {
            Log.e(TAG, "Invalid multi_app_appearance JSON: empty string")
            return null
        }
        return try {
            val tokener = JSONTokener(trimmed)
            val parsed = tokener.nextValue()
            if (parsed !is JSONObject || tokener.nextClean() != '\u0000') {
                Log.e(TAG, "Invalid multi_app_appearance JSON: expected a single JSON object")
                return null
            }
            normalize(parsed)
        } catch (e: Exception) {
            Log.e(TAG, "Invalid multi_app_appearance JSON: ${e.message}")
            null
        }
    }

    /**
     * Accepts either a [JSONObject] (nested inside `--es config`) or a JSON [String]
     * (stringified inside `--es config` or direct `--es multi_app_appearance`),
     * returning the normalized JSON string or `null` if invalid.
     */
    fun normalizeFromJsonValue(value: Any?): String? = when (value) {
        is JSONObject -> normalize(value)
        is String -> normalizeJson(value)
        else -> {
            Log.e(TAG, "Invalid multi_app_appearance value: expected a JSON object or JSON string")
            null
        }
    }

    /**
     * Normalizes a parsed [JSONObject] into the canonical `@kiosk_multi_app_appearance` JSON string.
     */
    fun normalize(obj: JSONObject): String {
        val rawBg = obj.opt("backgroundColor")
        val backgroundColor = if (rawBg is String && isHexColor(rawBg)) {
            rawBg.trim()
        } else {
            if (rawBg != null && rawBg !== JSONObject.NULL) {
                Log.w(
                    TAG,
                    "Invalid multi_app_appearance backgroundColor '$rawBg', using default $DEFAULT_BACKGROUND_COLOR",
                )
            }
            DEFAULT_BACKGROUND_COLOR
        }

        val rawTitle = obj.opt("title")
        val title = if (rawTitle is String) {
            rawTitle.take(MAX_TITLE_LENGTH)
        } else {
            DEFAULT_TITLE
        }

        val rawLogoUri = obj.opt("logoUri")
        val logoUri = if (rawLogoUri is String && rawLogoUri.startsWith("file://")) {
            rawLogoUri
        } else {
            if (rawLogoUri is String && rawLogoUri.isNotEmpty()) {
                Log.w(
                    TAG,
                    "Ignored multi_app_appearance logoUri '$rawLogoUri' (only file:// URIs are allowed)",
                )
            }
            DEFAULT_LOGO_URI
        }

        val showTitle = obj.opt("showTitle") as? Boolean ?: DEFAULT_SHOW_TITLE
        val showLogo = obj.opt("showLogo") as? Boolean ?: DEFAULT_SHOW_LOGO

        return JSONObject().apply {
            put("backgroundColor", backgroundColor)
            put("title", title)
            put("logoUri", logoUri)
            put("showTitle", showTitle)
            put("showLogo", showLogo)
        }.toString()
    }
}
