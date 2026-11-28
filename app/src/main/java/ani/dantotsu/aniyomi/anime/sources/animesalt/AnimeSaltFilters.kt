package ani.dantotsu.aniyomi.anime.sources.animesalt

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList

object AnimeSaltFilters {

    open class UriPartFilter(
        displayName: String,
        val vals: Array<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toUriPart(): String = vals[state].second
    }

    class TypeFilter : UriPartFilter(
        "Type",
        arrayOf(
            Pair("All Series", "/series/"),
            Pair("Movies", "/movies/"),
            Pair("Ongoing", "/category/status/ongoing/"),
            Pair("Anime Series", "/category/type/anime/?type=series"),
            Pair("Anime Movies", "/category/type/anime/?type=movies"),
            Pair("Cartoon Series", "/category/type/cartoon/?type=series"),
            Pair("Cartoon Movies", "/category/type/cartoon/?type=movies"),
        ),
    )

    class LanguageFilter : UriPartFilter(
        "Language",
        arrayOf(
            Pair("Any", ""),
            Pair("Hindi", "/category/language/hindi/"),
            Pair("English", "/category/language/english/"),
            Pair("Japanese", "/category/language/japanese/"),
            Pair("Tamil", "/category/language/tamil/"),
            Pair("Telugu", "/category/language/telugu/"),
            Pair("Bengali", "/category/language/bengali/"),
            Pair("Malayalam", "/category/language/malayalam/"),
            Pair("Kannada", "/category/language/kannada/"),
            Pair("Korean", "/category/language/korean/"),
        ),
    )

    class NetworkFilter : UriPartFilter(
        "Network / Platform",
        arrayOf(
            Pair("Any", ""),
            Pair("Crunchyroll", "/category/network/crunchyroll/"),
            Pair("Netflix", "/category/network/netflix/"),
            Pair("Prime Video", "/category/network/prime-video/"),
            Pair("Disney+", "/category/network/disney/"),
            Pair("Cartoon Network", "/category/network/cartoon-network/"),
            Pair("Hungama TV", "/category/network/hungama-tv/"),
            Pair("Sony YAY", "/category/network/sony-yay/"),
            Pair("Disney Channel", "/category/network/disney-channel/"),
        ),
    )

    val FILTER_LIST: AnimeFilterList
        get() = AnimeFilterList(
            AnimeFilter.Header("Filters apply when search query is empty"),
            LanguageFilter(),
            TypeFilter(),
            NetworkFilter(),
        )

    fun resolveBrowsePath(filters: AnimeFilterList): String {
        val lang = filters.filterIsInstance<LanguageFilter>().firstOrNull()?.toUriPart().orEmpty()
        if (lang.isNotEmpty()) return lang

        val network = filters.filterIsInstance<NetworkFilter>().firstOrNull()?.toUriPart().orEmpty()
        if (network.isNotEmpty()) return network

        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()?.toUriPart().orEmpty()
        return type.ifEmpty { "/series/" }
    }
}
