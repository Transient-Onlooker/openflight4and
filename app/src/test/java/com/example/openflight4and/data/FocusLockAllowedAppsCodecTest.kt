package com.example.openflight4and.data

import com.example.openflight4and.focus.FocusLockUtils
import com.example.openflight4and.model.FocusLockAllowedAppEntry
import com.example.openflight4and.model.FocusLockAllowedAppsCodec
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FocusLockAllowedAppsCodecTest {

    @Test
    fun decode_blankOrNull_returnsNull() {
        assertNull(FocusLockAllowedAppsCodec.decode(null))
        assertNull(FocusLockAllowedAppsCodec.decode(""))
        assertNull(FocusLockAllowedAppsCodec.decode("   "))
    }

    @Test
    fun decode_legacyList_preservesOrderAndUsesEmptyCategory() {
        val raw = """["com.zeta.app", " com.alpha.app ", "", "com.beta.app"]"""

        val decoded = FocusLockAllowedAppsCodec.decode(raw)

        assertEquals(
            listOf(
                FocusLockAllowedAppEntry("com.zeta.app", ""),
                FocusLockAllowedAppEntry("com.alpha.app", ""),
                FocusLockAllowedAppEntry("com.beta.app", "")
            ),
            decoded
        )
    }

    @Test
    fun encodeAndDecode_v2Storage_roundTripsOrderAndCategories() {
        val entries = listOf(
            FocusLockAllowedAppEntry("com.study.dict", "학습"),
            FocusLockAllowedAppEntry("com.work.mail", "업무"),
            FocusLockAllowedAppEntry("com.study.notes", "학습"),
            FocusLockAllowedAppEntry("com.misc.calc", "")
        )

        val encoded = FocusLockAllowedAppsCodec.encode(entries)
        val decoded = FocusLockAllowedAppsCodec.decode(encoded)

        assertEquals(entries, decoded)
    }

    @Test(expected = SerializationException::class)
    fun decode_malformedJson_throws() {
        FocusLockAllowedAppsCodec.decode("{not-valid-json")
    }

    @Test
    fun normalize_deduplicatesKeepingFirst_appendsSelfAndGoogleAppForGemini() {
        val raw = listOf(
            FocusLockAllowedAppEntry(" com.b ", " 학습 "),
            FocusLockAllowedAppEntry("", "ignored"),
            FocusLockAllowedAppEntry("com.a", ""),
            FocusLockAllowedAppEntry("com.b", "다른카테고리"),
            FocusLockAllowedAppEntry(FocusLockUtils.GeminiPackageName, "AI")
        )

        val normalized = FocusLockAllowedAppsCodec.normalize(
            entries = raw,
            selfPackageName = "com.openflight4and.app"
        )

        assertEquals(
            listOf(
                FocusLockAllowedAppEntry("com.b", "학습"),
                FocusLockAllowedAppEntry("com.a", ""),
                FocusLockAllowedAppEntry(FocusLockUtils.GeminiPackageName, "AI"),
                FocusLockAllowedAppEntry("com.openflight4and.app", ""),
                FocusLockAllowedAppEntry(FocusLockUtils.GoogleAppPackageName, "")
            ),
            normalized
        )
    }

    @Test
    fun togglePackage_preservesOrderAndPairsGeminiWithGoogleApp() {
        val initial = listOf(
            FocusLockAllowedAppEntry("com.first", "A"),
            FocusLockAllowedAppEntry("com.second", "B")
        )

        val addedGemini = FocusLockAllowedAppsCodec.togglePackage(
            entries = initial,
            packageName = FocusLockUtils.GeminiPackageName,
            enabled = true,
            category = "AI"
        )
        assertEquals(
            listOf("com.first", "com.second", FocusLockUtils.GeminiPackageName, FocusLockUtils.GoogleAppPackageName),
            addedGemini.map { it.packageName }
        )

        val removedGemini = FocusLockAllowedAppsCodec.togglePackage(
            entries = addedGemini,
            packageName = FocusLockUtils.GeminiPackageName,
            enabled = false
        )
        assertEquals(initial, removedGemini)
    }

    @Test
    fun updateCategory_updatesOnlyTargetWithoutChangingOrder() {
        val entries = listOf(
            FocusLockAllowedAppEntry("com.a", "Old"),
            FocusLockAllowedAppEntry("com.b", "Keep"),
            FocusLockAllowedAppEntry("com.c", "")
        )

        val updated = FocusLockAllowedAppsCodec.updateCategory(entries, "com.a", " New ")

        assertEquals(
            listOf(
                FocusLockAllowedAppEntry("com.a", "New"),
                FocusLockAllowedAppEntry("com.b", "Keep"),
                FocusLockAllowedAppEntry("com.c", "")
            ),
            updated
        )
    }

    @Test
    fun moveWithinCategory_swapsOnlyWithinMatchingCategoryAndIgnoresBounds() {
        val entries = listOf(
            FocusLockAllowedAppEntry("com.study.1", "Study"),
            FocusLockAllowedAppEntry("com.work.1", "Work"),
            FocusLockAllowedAppEntry("com.study.2", "Study")
        )

        val movedUp = FocusLockAllowedAppsCodec.moveWithinCategory(entries, "com.study.2", delta = -1)
        assertEquals(
            listOf(
                FocusLockAllowedAppEntry("com.study.2", "Study"),
                FocusLockAllowedAppEntry("com.work.1", "Work"),
                FocusLockAllowedAppEntry("com.study.1", "Study")
            ),
            movedUp
        )

        // Already at top of Study category -> no-op
        assertEquals(movedUp, FocusLockAllowedAppsCodec.moveWithinCategory(movedUp, "com.study.2", delta = -1))
        // Already at bottom of Study category -> no-op
        assertEquals(movedUp, FocusLockAllowedAppsCodec.moveWithinCategory(movedUp, "com.study.1", delta = 1))
    }

    @Test
    fun moveOverall_swapsAdjacentItemsAndRespectsBounds() {
        val entries = listOf(
            FocusLockAllowedAppEntry("com.a"),
            FocusLockAllowedAppEntry("com.b"),
            FocusLockAllowedAppEntry("com.c")
        )

        val movedDown = FocusLockAllowedAppsCodec.moveOverall(entries, "com.a", delta = 1)
        assertEquals(listOf("com.b", "com.a", "com.c"), movedDown.map { it.packageName })
        assertEquals(entries, FocusLockAllowedAppsCodec.moveOverall(entries, "com.a", delta = -1))
        assertEquals(entries, FocusLockAllowedAppsCodec.moveOverall(entries, "com.c", delta = 1))
    }

    @Test
    fun groupByCategory_preservesNamedOrderAndPlacesUncategorizedLast() {
        val entries = listOf(
            FocusLockAllowedAppEntry("com.misc.1", ""),
            FocusLockAllowedAppEntry("com.work.1", "Work"),
            FocusLockAllowedAppEntry("com.study.1", "Study"),
            FocusLockAllowedAppEntry("com.work.2", "Work"),
            FocusLockAllowedAppEntry("com.misc.2", "")
        )

        val grouped = FocusLockAllowedAppsCodec.groupByCategory(entries)

        assertEquals(
            listOf(
                "Work" to listOf(
                    FocusLockAllowedAppEntry("com.work.1", "Work"),
                    FocusLockAllowedAppEntry("com.work.2", "Work")
                ),
                "Study" to listOf(
                    FocusLockAllowedAppEntry("com.study.1", "Study")
                ),
                "" to listOf(
                    FocusLockAllowedAppEntry("com.misc.1", ""),
                    FocusLockAllowedAppEntry("com.misc.2", "")
                )
            ),
            grouped
        )
        assertEquals(listOf("Work", "Study"), FocusLockAllowedAppsCodec.existingCategories(entries))
    }

    @Test
    fun groupByCategory_onlyUncategorized_returnsSingleEmptyGroup() {
        val entries = listOf(
            FocusLockAllowedAppEntry("com.z"),
            FocusLockAllowedAppEntry("com.a")
        )

        assertEquals(listOf("" to entries), FocusLockAllowedAppsCodec.groupByCategory(entries))
    }
}
