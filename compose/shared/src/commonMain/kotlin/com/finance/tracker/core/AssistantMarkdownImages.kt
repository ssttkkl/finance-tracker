package com.finance.tracker.core

import coil3.PlatformContext
import coil3.ImageLoader
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.serviceLoaderEnabled
import coil3.svg.SvgDecoder
import io.ktor.client.HttpClient
import io.ktor.http.URLProtocol
import io.ktor.http.Url

internal fun assistantMarkdownWebUrl(value: String, httpsOnly: Boolean): Boolean {
    if (value.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return false
    val authority = value.substringAfter("://", "").takeWhile { it !in "/?#" }
    if (authority.isEmpty()) return false
    val scheme = value.substringBefore("://").lowercase()
    if (scheme != "https" && (httpsOnly || scheme != "http")) return false
    val url = runCatching { Url(value) }.getOrNull() ?: return false
    return url.host.isNotBlank() && url.user == null && url.password == null &&
        (url.protocol == URLProtocol.HTTPS || (!httpsOnly && url.protocol == URLProtocol.HTTP))
}

@OptIn(coil3.annotation.ExperimentalCoilApi::class)
internal class AssistantMarkdownImages(context: PlatformContext) {
    private val client = HttpClient { followRedirects = false }
    val loader = ImageLoader.Builder(context)
        .serviceLoaderEnabled(false)
        .diskCache(null)
        .components {
            add(KtorNetworkFetcherFactory(httpClient = client))
            add(SvgDecoder.Factory())
        }
        .build()

    fun close() {
        loader.shutdown()
        client.close()
    }
}
