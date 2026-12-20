package com.example.openflight4and.model

import com.example.openflight4and.focus.FocusLockUtils
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class FocusLockAllowedAppEntry(
    val packageName: String,
    val category: String = DEFAULT_CATEGORY
) {
    companion object {
        const val DEFAULT_CATEGORY = ""
    }
}

@Serializable
data class FocusLockAllowedAppsStorage(
    val version: Int = CURRENT_VERSION,
    val entries: List<FocusLockAllowedAppEntry> = emptyList()
) {
    companion object {
        const val CURRENT_VERSION = 2
    }
}

object FocusLockAllowedAppsCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * Decodes either legacy v1 JSON (`List<String>`) or v2 JSON (`FocusLockAllowedAppsStorage`).
     * Returns `null` when [raw] is null or blank. Throws on malformed JSON so callers can log/recover.
     */
    fun decode(raw: String?): List<FocusLockAllowedAppEntry>? {
        if (raw.isNullOrBlank()) {
            return null
        }
        val trimmed = raw.trim()
        return if (trimmed.startsWith("{")) {
            json.decodeFromString(FocusLockAllowedAppsStorage.serializer(), trimmed).entries
        } else {
            json.decodeFromString<List<String>>(trimmed)
                .mapNotNull { packageName ->
                    val normalized = packageName.trim()
                    if (normalized.isEmpty()) null else FocusLockAllowedAppEntry(packageName = normalized)
                }
        }
    }

    fun encode(entries: List<FocusLockAllowedAppEntry>): String {
        return json.encodeToString(
            FocusLockAllowedAppsStorage.serializer(),
            FocusLockAllowedAppsStorage(
                version = FocusLockAllowedAppsStorage.CURRENT_VERSION,
                entries = entries
            )
        )
    }

    fun normalize(
        entries: List<FocusLockAllowedAppEntry>,
        selfPackageName: String,
        geminiPackageName: String = FocusLockUtils.GeminiPackageName,
        googleAppPackageName: String = FocusLockUtils.GoogleAppPackageName
    ): List<FocusLockAllowedAppEntry> {
        val result = ArrayList<FocusLockAllowedAppEntry>(entries.size + 2)
        val seen = LinkedHashSet<String>()

        entries.forEach { entry ->
            val packageName = entry.packageName.trim()
            if (packageName.isNotEmpty() && seen.add(packageName)) {
                result.add(
                    FocusLockAllowedAppEntry(
                        packageName = packageName,
                        category = entry.category.trim()
                    )
                )
            }
        }

        val normalizedSelf = selfPackageName.trim()
        if (normalizedSelf.isNotEmpty() && seen.add(normalizedSelf)) {
            result.add(FocusLockAllowedAppEntry(packageName = normalizedSelf))
        }

        if (geminiPackageName in seen && googleAppPackageName !in seen) {
            seen.add(googleAppPackageName)
            result.add(FocusLockAllowedAppEntry(packageName = googleAppPackageName))
        }

        return result
    }

    fun togglePackage(
        entries: List<FocusLockAllowedAppEntry>,
        packageName: String,
        enabled: Boolean,
        category: String = FocusLockAllowedAppEntry.DEFAULT_CATEGORY,
        geminiPackageName: String = FocusLockUtils.GeminiPackageName,
        googleAppPackageName: String = FocusLockUtils.GoogleAppPackageName
    ): List<FocusLockAllowedAppEntry> {
        val normalizedPackage = packageName.trim()
        if (normalizedPackage.isEmpty()) {
            return entries
        }

        return if (enabled) {
            val updated = entries.toMutableList()
            if (updated.none { it.packageName == normalizedPackage }) {
                updated.add(
                    FocusLockAllowedAppEntry(
                        packageName = normalizedPackage,
                        category = category.trim()
                    )
                )
            }
            if (
                normalizedPackage == geminiPackageName &&
                updated.none { it.packageName == googleAppPackageName }
            ) {
                updated.add(FocusLockAllowedAppEntry(packageName = googleAppPackageName))
            }
            updated
        } else {
            entries.filterNot { entry ->
                entry.packageName == normalizedPackage ||
                    (normalizedPackage == geminiPackageName && entry.packageName == googleAppPackageName)
            }
        }
    }

    fun updateCategory(
        entries: List<FocusLockAllowedAppEntry>,
        packageName: String,
        category: String
    ): List<FocusLockAllowedAppEntry> {
        val normalizedCategory = category.trim()
        return entries.map { entry ->
            if (entry.packageName == packageName) {
                entry.copy(category = normalizedCategory)
            } else {
                entry
            }
        }
    }

    fun moveWithinCategory(
        entries: List<FocusLockAllowedAppEntry>,
        packageName: String,
        delta: Int
    ): List<FocusLockAllowedAppEntry> {
        if (delta == 0) return entries
        val targetIndex = entries.indexOfFirst { it.packageName == packageName }
        if (targetIndex < 0) return entries

        val targetCategory = entries[targetIndex].category
        val sameCategoryIndices = entries.indices.filter { entries[it].category == targetCategory }
        val positionInCategory = sameCategoryIndices.indexOf(targetIndex)
        val swapPositionInCategory = positionInCategory + if (delta < 0) -1 else 1
        if (swapPositionInCategory !in sameCategoryIndices.indices) {
            return entries
        }

        val swapIndex = sameCategoryIndices[swapPositionInCategory]
        return entries.toMutableList().apply {
            val temp = this[targetIndex]
            this[targetIndex] = this[swapIndex]
            this[swapIndex] = temp
        }
    }

    fun moveOverall(
        entries: List<FocusLockAllowedAppEntry>,
        packageName: String,
        delta: Int
    ): List<FocusLockAllowedAppEntry> {
        if (delta == 0) return entries
        val targetIndex = entries.indexOfFirst { it.packageName == packageName }
        if (targetIndex < 0) return entries

        val swapIndex = targetIndex + if (delta < 0) -1 else 1
        if (swapIndex !in entries.indices) {
            return entries
        }

        return entries.toMutableList().apply {
            val temp = this[targetIndex]
            this[targetIndex] = this[swapIndex]
            this[swapIndex] = temp
        }
    }

    fun groupByCategory(
        entries: List<FocusLockAllowedAppEntry>
    ): List<Pair<String, List<FocusLockAllowedAppEntry>>> {
        if (entries.isEmpty()) return emptyList()
        val grouped = LinkedHashMap<String, MutableList<FocusLockAllowedAppEntry>>()
        entries.forEach { entry ->
            grouped.getOrPut(entry.category.trim()) { mutableListOf() }.add(entry)
        }

        val namedGroups = grouped.entries
            .filter { it.key.isNotEmpty() }
            .map { it.key to it.value.toList() }
        val uncategorized = grouped[FocusLockAllowedAppEntry.DEFAULT_CATEGORY]?.toList()

        return buildList {
            addAll(namedGroups)
            if (!uncategorized.isNullOrEmpty()) {
                add(FocusLockAllowedAppEntry.DEFAULT_CATEGORY to uncategorized)
            }
        }
    }

    fun existingCategories(entries: List<FocusLockAllowedAppEntry>): List<String> {
        return entries
            .map { it.category.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }
}
