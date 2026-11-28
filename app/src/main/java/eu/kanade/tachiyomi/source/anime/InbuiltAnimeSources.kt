package eu.kanade.tachiyomi.source.anime

import android.content.Context
import ani.dantotsu.aniyomi.anime.sources.anikoto.Anikoto
import ani.dantotsu.aniyomi.anime.sources.animesalt.AnimeSalt
import eu.kanade.tachiyomi.animesource.AnimeSource

object InbuiltAnimeSources {

    fun createSources(context: Context): List<AnimeSource> {
        val anikotoPrefs = context.getSharedPreferences("anikoto_inbuilt", Context.MODE_PRIVATE)
        val animeSaltPrefs = context.getSharedPreferences("animesalt_inbuilt", Context.MODE_PRIVATE)
        return listOf(
            Anikoto(anikotoPrefs),
            AnimeSalt(animeSaltPrefs),
        )
    }
}
