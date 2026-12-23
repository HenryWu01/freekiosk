package com.freekiosk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiAppAppearanceConfigTest {

    @Test
    fun normalizesFullCustomAppearance() {
        val input = """{"backgroundColor":"#ffffff","title":"Mawson Technology","logoUri":"file:///data/user/0/com.freekiosk/files/logo.png","showTitle":false,"showLogo":false}"""
        val normalized = MultiAppAppearanceConfig.normalizeJson(input)
        assertNotNull(normalized)

        val out = JSONObject(normalized!!)
        assertEquals("#ffffff", out.getString("backgroundColor"))
        assertEquals("Mawson Technology", out.getString("title"))
        assertEquals("file:///data/user/0/com.freekiosk/files/logo.png", out.getString("logoUri"))
        assertFalse(out.getBoolean("showTitle"))
        assertFalse(out.getBoolean("showLogo"))
    }

    @Test
    fun fillsDefaultsForPartialObject() {
        val normalized = MultiAppAppearanceConfig.normalizeJson("""{"backgroundColor":"#ffffff"}""")
        assertNotNull(normalized)

        val out = JSONObject(normalized!!)
        assertEquals("#ffffff", out.getString("backgroundColor"))
        assertEquals(MultiAppAppearanceConfig.DEFAULT_TITLE, out.getString("title"))
        assertEquals(MultiAppAppearanceConfig.DEFAULT_LOGO_URI, out.getString("logoUri"))
        assertTrue(out.getBoolean("showTitle"))
        assertTrue(out.getBoolean("showLogo"))
    }

    @Test
    fun resetsToDefaultsOnEmptyObject() {
        val normalized = MultiAppAppearanceConfig.normalizeJson("{}")
        assertNotNull(normalized)

        val out = JSONObject(normalized!!)
        assertEquals(MultiAppAppearanceConfig.DEFAULT_BACKGROUND_COLOR, out.getString("backgroundColor"))
        assertEquals(MultiAppAppearanceConfig.DEFAULT_TITLE, out.getString("title"))
        assertEquals(MultiAppAppearanceConfig.DEFAULT_LOGO_URI, out.getString("logoUri"))
        assertTrue(out.getBoolean("showTitle"))
        assertTrue(out.getBoolean("showLogo"))
    }

    @Test
    fun normalizesInvalidFieldsConsistentlyWithTypeScript() {
        val input = JSONObject().apply {
            put("backgroundColor", "invalid")
            put("title", "")
            put("showTitle", "false")
            put("showLogo", 0)
            put("logoUri", "https://example.com/logo.png")
            put("extraField", "ignored")
        }
        val out = JSONObject(MultiAppAppearanceConfig.normalize(input))
        assertEquals(MultiAppAppearanceConfig.DEFAULT_BACKGROUND_COLOR, out.getString("backgroundColor"))
        assertEquals("", out.getString("title"))
        assertEquals("", out.getString("logoUri"))
        assertTrue(out.getBoolean("showTitle"))
        assertTrue(out.getBoolean("showLogo"))
        assertFalse(out.has("extraField"))
    }

    @Test
    fun trimsBackgroundColorAndTruncatesLongTitle() {
        val longTitle = "A".repeat(150)
        val input = JSONObject().apply {
            put("backgroundColor", " #ABCDEF ")
            put("title", longTitle)
            put("showLogo", false)
        }
        val out = JSONObject(MultiAppAppearanceConfig.normalize(input))
        assertEquals("#ABCDEF", out.getString("backgroundColor"))
        assertEquals(100, out.getString("title").length)
        assertFalse(out.getBoolean("showLogo"))
    }

    @Test
    fun rejectsShortOrUnprefixedHexColors() {
        for (bad in listOf("#fff", "ffffff", "white", "#12345g", "")) {
            val out = JSONObject(MultiAppAppearanceConfig.normalize(JSONObject().put("backgroundColor", bad)))
            assertEquals(MultiAppAppearanceConfig.DEFAULT_BACKGROUND_COLOR, out.getString("backgroundColor"))
        }
    }

    @Test
    fun handlesNullJsonFieldValuesAsDefaults() {
        val input = JSONObject().apply {
            put("backgroundColor", JSONObject.NULL)
            put("title", JSONObject.NULL)
            put("logoUri", JSONObject.NULL)
            put("showTitle", JSONObject.NULL)
            put("showLogo", JSONObject.NULL)
        }
        val out = JSONObject(MultiAppAppearanceConfig.normalize(input))
        assertEquals(MultiAppAppearanceConfig.DEFAULT_BACKGROUND_COLOR, out.getString("backgroundColor"))
        assertEquals(MultiAppAppearanceConfig.DEFAULT_TITLE, out.getString("title"))
        assertEquals(MultiAppAppearanceConfig.DEFAULT_LOGO_URI, out.getString("logoUri"))
        assertTrue(out.getBoolean("showTitle"))
        assertTrue(out.getBoolean("showLogo"))
    }

    @Test
    fun acceptsNestedObjectOrJsonStringFromConfig() {
        val fromObj = MultiAppAppearanceConfig.normalizeFromJsonValue(
            JSONObject().put("backgroundColor", "#ffffff")
        )
        val fromStr = MultiAppAppearanceConfig.normalizeFromJsonValue(
            """{"backgroundColor":"#ffffff"}"""
        )
        assertNotNull(fromObj)
        assertNotNull(fromStr)
        assertEquals("#ffffff", JSONObject(fromObj!!).getString("backgroundColor"))
        assertEquals("#ffffff", JSONObject(fromStr!!).getString("backgroundColor"))
    }

    @Test
    fun rejectsInvalidJsonAndNonObjectValues() {
        assertNull(MultiAppAppearanceConfig.normalizeJson(""))
        assertNull(MultiAppAppearanceConfig.normalizeJson("   "))
        assertNull(MultiAppAppearanceConfig.normalizeJson("{broken"))
        assertNull(MultiAppAppearanceConfig.normalizeJson("{backgroundColor:#ffffff}"))
        assertNull(MultiAppAppearanceConfig.normalizeJson("[]"))
        assertNull(MultiAppAppearanceConfig.normalizeJson("\"hello\""))
        assertNull(MultiAppAppearanceConfig.normalizeJson("123"))
        assertNull(MultiAppAppearanceConfig.normalizeJson("""{"backgroundColor":"#ffffff"} extra"""))
        assertNull(MultiAppAppearanceConfig.normalizeJson("""{"backgroundColor":"#ffffff"}{"title":"x"}"""))

        assertNull(MultiAppAppearanceConfig.normalizeFromJsonValue(null))
        assertNull(MultiAppAppearanceConfig.normalizeFromJsonValue(JSONObject.NULL))
        assertNull(MultiAppAppearanceConfig.normalizeFromJsonValue(JSONArray()))
        assertNull(MultiAppAppearanceConfig.normalizeFromJsonValue(42))
        assertNull(MultiAppAppearanceConfig.normalizeFromJsonValue(true))
    }

    @Test
    fun isRecognizedAsKnownAdbKey() {
        assertTrue(MultiAppAppearanceConfig.ADB_KEY in MainActivity.ADB_SPECIAL_KEYS)
        assertFalse(MainActivity.isUnknownAdbExtra(MultiAppAppearanceConfig.ADB_KEY))
    }
}
