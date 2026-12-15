package app.koma.reader.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.koma.reader.core.Manga
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
internal fun coverModel(m: Manga): ImageRequest {
    val context = LocalContext.current
    return remember(context, m.sourceId, m.cover, m.url) {
        val request = ImageRequest.Builder(context).data(m.cover)
        coverReferer(m)?.let {
            request.httpHeaders(NetworkHeaders.Builder().set("Referer", it).build())
        }
        request.build()
    }
}

// These image hosts require the publisher's origin. Never include a title path or query.
internal fun coverReferer(m: Manga): String? {
    val imageHost = when (m.sourceId) {
        "kt-webtoons_en", "kt-webtoons_zh" -> "webtoon-phinf.pstatic.net"
        "kt-naver_webtoon" -> "image-comic.pstatic.net"
        "kt-readmanga_ru" -> "rm.one-way.work"
        else -> return null
    }
    val image = m.cover.toHttpUrlOrNull() ?: return null
    if (!image.isHttps || image.host != imageHost || image.port != 443) return null
    val page = m.url.toHttpUrlOrNull() ?: return null
    if (!page.isHttps || page.port != 443) return null
    return "https://${page.host}/"
}
