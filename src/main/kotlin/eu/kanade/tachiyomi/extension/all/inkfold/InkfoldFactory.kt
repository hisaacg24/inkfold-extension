package eu.kanade.tachiyomi.extension.all.inkfold

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory

class InkfoldFactory : SourceFactory {
    override fun createSources(): List<Source> = listOf(Inkfold())
}
