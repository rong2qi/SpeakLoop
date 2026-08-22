package com.fireprogram.speakloop.contract.v1

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The selected practice subject.  A custom subject is deliberately session-scoped
 * data: clients must not assume it is returned by, or recoverable from, an API.
 */
@Serializable
sealed interface PracticeTopicV1

@Serializable
@SerialName("daily")
data class DailyPracticeTopicV1(
    val topicId: String,
    val catalogVersion: Int,
) : PracticeTopicV1

@Serializable
@SerialName("custom")
data class CustomPracticeTopicV1(
    val normalizedText: String,
) : PracticeTopicV1

data class DailyPracticeTopicDefinitionV1(
    val topicId: String,
    val catalogVersion: Int,
    /** Fixed catalog copy only; never derived from user text. */
    val titleZh: String,
    /** Fixed provider scope only; never derived from user text. */
    val providerScopeEn: String,
)

/** Shared, frozen validation so every client and the server count Unicode identically. */
object PracticeTopicPolicyV1 {
    const val CATALOG_VERSION = 1

    val dailyCatalog: List<DailyPracticeTopicDefinitionV1> = listOf(
        DailyPracticeTopicDefinitionV1("daily-routines", CATALOG_VERSION, "日常作息", "daily routines and everyday life"),
        DailyPracticeTopicDefinitionV1("work-and-study", CATALOG_VERSION, "工作与学习", "work, study, and learning"),
        DailyPracticeTopicDefinitionV1("food-and-cooking", CATALOG_VERSION, "食物与烹饪", "food, meals, and cooking"),
        DailyPracticeTopicDefinitionV1("travel-and-transport", CATALOG_VERSION, "旅行与交通", "travel and transportation"),
        DailyPracticeTopicDefinitionV1("health-and-habits", CATALOG_VERSION, "健康与习惯", "health and healthy habits"),
    )

    val defaultDaily: DailyPracticeTopicV1 = DailyPracticeTopicV1("daily-routines", CATALOG_VERSION)

    private val byKey = dailyCatalog.associateBy { it.topicId to it.catalogVersion }

    fun definition(topic: DailyPracticeTopicV1): DailyPracticeTopicDefinitionV1? =
        byKey[topic.topicId to topic.catalogVersion]

    /** Unicode whitespace trim plus code-point (not UTF-16 code-unit) bounds. */
    fun normalizeCustom(text: String): String {
        val normalized = text.trim { it.isWhitespace() }
        val points = normalized.codePointCount(0, normalized.length)
        require(points in 1..200) { "Custom practice topic must contain 1 to 200 Unicode code points" }
        return normalized
    }

    fun normalize(topic: PracticeTopicV1?): PracticeTopicV1 {
        val resolved: PracticeTopicV1 = topic ?: defaultDaily
        return when (resolved) {
        is DailyPracticeTopicV1 -> resolved.also {
            require(definition(it) != null) { "Unknown daily practice topic or catalog version" }
        }
        is CustomPracticeTopicV1 -> CustomPracticeTopicV1(normalizeCustom(resolved.normalizedText))
        }
    }

    fun providerScope(topic: PracticeTopicV1): String = when (topic) {
        is DailyPracticeTopicV1 -> requireNotNull(definition(topic)).providerScopeEn
        is CustomPracticeTopicV1 -> topic.normalizedText
    }
}
