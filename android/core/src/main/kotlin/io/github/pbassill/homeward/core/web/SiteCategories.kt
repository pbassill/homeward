package io.github.pbassill.homeward.core.web

import io.github.pbassill.homeward.core.encoding.HomewardJson
import kotlinx.serialization.Serializable

@Serializable
data class SiteCategory(val id: String, val title: String)

/**
 * One site in the built-in list. While [reviewed] is false nobody has opened and checked the site,
 * and the app must say so.
 *
 * @property embedHosts other hosts the site shows inside its own pages, which must be allowed too.
 */
@Serializable
data class CategorySite(
    val host: String,
    val category: String,
    val reason: String,
    val embedHosts: List<String> = emptyList(),
    val reviewed: Boolean = false,
    val reviewer: String? = null,
    val reviewedOn: String? = null,
)

@Serializable
data class SiteCategories(val categories: List<SiteCategory>, val sites: List<CategorySite>) {
    private val byCategory: Map<String, List<CategorySite>> by lazy { sites.groupBy { it.category } }

    fun has(category: String): Boolean = categories.any { it.id == category }

    fun sitesIn(category: String): List<CategorySite> = byCategory[category].orEmpty()

    fun hostsIn(category: String): List<String> = sitesIn(category).flatMap { listOf(it.host) + it.embedHosts }

    companion object {
        private const val RESOURCE = "/homeward/categories.json"

        /** The list shipped with the app. It is part of the build, so failing to read it is a bug. */
        val builtIn: SiteCategories by lazy {
            val stream = checkNotNull(SiteCategories::class.java.getResourceAsStream(RESOURCE)) { "$RESOURCE is missing" }
            HomewardJson.decodeFromString(serializer(), stream.use { it.readBytes().decodeToString() })
        }
    }
}
