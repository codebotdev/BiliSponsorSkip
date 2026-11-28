package com.retrsoft.bilisponsorskip.adblock

import org.junit.Assert.*
import org.junit.Test

class AdBlockRulesTest {
    @Test
    fun recognizesOnlyTheSelectedHomeAdIdentifiers() {
        listOf("cm", "CM", "cm_v2", "CM_V2", "small_cover_ad_av", "ad_av").forEach {
            assertTrue(it, AdBlockRules.isAdIdentifier(it))
        }
        listOf(null, "", "av", "small_cover_v2", "banner", "cm_v3", "AD_AV", "cm_other").forEach {
            assertFalse(it, AdBlockRules.isAdIdentifier(it))
        }
    }

    @Test
    fun preservesCompoundCardIdentifiersEvenWhenTheyContainAdTokens() {
        listOf("cm_v2:3", "cm:1", "ad_av:2", "type:small_cover_ad_av", "https://example.com/ad_av").forEach {
            assertFalse(it, AdBlockRules.isAdIdentifier(it))
        }
    }

    @Test
    fun matchesOnlyExactActivityPathsOnBilibiliApiHosts() {
        val paths = listOf(
            "/pgc/activity/deliver/material/receive",
            "/x/vip/gsm/activity/preload",
            "/pgc/season/player/ogv/cards",
        )
        paths.forEach { path ->
            assertTrue(AdBlockRules.isActivityMaterialUrl("https://api.bilibili.com$path?source=player"))
            assertTrue(AdBlockRules.isActivityMaterialUrl("http://app.bilibili.com$path"))
            assertTrue(AdBlockRules.isActivityMaterialUrl("https://API.BILIBILI.COM$path"))
            assertFalse(AdBlockRules.isActivityMaterialUrl("https://api.bilibili.com$path/extra"))
            assertFalse(AdBlockRules.isActivityMaterialUrl("https://example.com$path"))
            assertFalse(AdBlockRules.isActivityMaterialUrl("https://api.bilibili.com.example.com$path"))
            assertFalse(AdBlockRules.isActivityMaterialUrl("https://api.bilibili.com/ordinary?next=$path"))
            assertFalse(AdBlockRules.isActivityMaterialUrl("https://user@api.bilibili.com$path"))
            assertFalse(AdBlockRules.isActivityMaterialUrl("ftp://api.bilibili.com$path"))
        }
    }

    @Test
    fun preservesNormalVideoAndAccountApiResponsesAndMalformedUrls() {
        listOf(
            "https://api.bilibili.com/x/player/playurl",
            "https://api.bilibili.com/x/web-interface/view",
            "https://api.bilibili.com/x/space/wbi/acc/info",
            "https://api.bilibili.com/x/vip/gsm/activity/%70reload",
            "/x/vip/gsm/activity/preload", "", "not a URL", "https://[bad",
        ).forEach { assertFalse(it, AdBlockRules.isActivityMaterialUrl(it)) }
    }

    @Test
    fun emptiesMaterialReferencesWithoutChangingPrimitiveStatusOrStaticFields() {
        val response = MaterialSuccess()
        val failures = mutableListOf<Throwable>()
        val staticValue = MaterialSuccess.shared
        assertEquals(2, AdBlockRules.clearMaterialReferences(response, failures::add))
        assertNull(response.data)
        assertNull(response.message)
        assertEquals(200, response.status)
        assertTrue(response.successful)
        assertSame(staticValue, MaterialSuccess.shared)
        assertTrue(failures.toString(), failures.isEmpty())
        assertEquals(0, AdBlockRules.clearMaterialReferences(response, failures::add))
    }

    @Test
    fun placeholderBindingUsesIdentityAndNeverInterceptsAnOriginalEntry() {
        val entries = AdPlaceholderEntries()
        val replaced = EqualEntry()
        val original = EqualEntry()
        assertEquals(replaced, original)
        entries.add(replaced)
        assertTrue(entries.containsAny(arrayOf(null, replaced)))
        assertFalse(entries.containsAny(arrayOf(original)))
        assertFalse(entries.containsAny(arrayOf(null)))
        assertFalse(entries.containsAny(emptyArray()))
    }

    private class EqualEntry {
        override fun equals(other: Any?): Boolean = other is EqualEntry
        override fun hashCode(): Int = 1
    }

    private class MaterialSuccess {
        var data: Any? = Any()
        var message: String? = "activity material"
        var status: Int = 200
        var successful: Boolean = true

        companion object {
            @JvmField val shared = Any()
        }
    }
}
