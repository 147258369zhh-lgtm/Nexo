package io.github.mangi.nexo.ui.screens.artwork

import android.content.Context
import io.github.mangi.nexo.data.repository.WebArtworkBundle
import io.github.mangi.nexo.data.repository.WebArtworkStore
import java.io.OutputStream

internal class NexoWebArtworkBundle(val snapshot: WebArtworkBundle) {
    val id get() = snapshot.id
    val title get() = snapshot.title
    val entry get() = snapshot.entry
    val root get() = snapshot.root
    val source get() = snapshot.source
    val thumbnail get() = snapshot.thumbnail
    val webOriginHost: String get() = "$id.nexo-artwork.invalid"
}

internal object NexoWebArtworkStore {
    fun accepts(language: String?, source: String) = WebArtworkStore.accepts(language, source)
    fun resourcePath(from: String, reference: String) = WebArtworkStore.resourcePath(from, reference)
    suspend fun prepareSource(context: Context, source: String, language: String?, title: String = "网页作品") =
        WebArtworkStore.prepareSource(context, source, language, title).let(::NexoWebArtworkBundle)
    suspend fun prepareArtifact(context: Context, artifactId: String) = WebArtworkStore.prepareArtifact(context, artifactId).let(::NexoWebArtworkBundle)
    fun thumbnail(context: Context, artifactId: String) = WebArtworkStore.thumbnail(context, artifactId)
    fun load(context: Context, id: String) = WebArtworkStore.load(context, id)?.let(::NexoWebArtworkBundle)
    suspend fun export(bundle: NexoWebArtworkBundle, output: OutputStream) =
        WebArtworkStore.export(bundle.snapshot, output)
}
