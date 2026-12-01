package com.trajectorypro.solo.formkit.media

import java.net.URI
import java.net.URLDecoder

private val ID = Regex("""^[\w-]{6,}$""")
private val PATH_ID = Regex("""^/(?:shorts|embed|live)/([\w-]+)""")
private val HOST_PREFIX = Regex("""^www\.|^m\.""")

/**
 * The privacy-enhanced embed URL for a YouTube [src], or `null` when it is not YouTube (a port of
 * the reference `youtubeVideoId`). Handles `watch?v=ID`, `youtu.be/ID`, `/shorts/ID`, `/embed/ID`
 * and `/live/ID`; the id is at least 6 of `[A-Za-z0-9_-]`.
 */
fun youtubeEmbedUrl(src: String): String? {
    val uri = try {
        URI(src.trim())
    } catch (_: Exception) {
        return null
    }
    if (uri.scheme == null) return null
    val host = uri.host?.lowercase()?.replaceFirst(HOST_PREFIX, "") ?: return null
    val path = uri.rawPath.orEmpty()
    val id = when (host) {
        "youtu.be" -> path.split('/').getOrNull(1)
        "youtube.com", "youtube-nocookie.com" ->
            if (path == "/watch") queryParam(uri.rawQuery, "v") else PATH_ID.find(path)?.groupValues?.get(1)
        else -> null
    }
    return if (id != null && ID.matches(id)) "https://www.youtube-nocookie.com/embed/$id" else null
}

/**
 * Whether the embed WebView may navigate to [url]: only `https://www.youtube-nocookie.com/embed/...`.
 * Everything else (other hosts, `youtube.com` pages, `javascript:` and non-https schemes) is blocked.
 */
fun isAllowedEmbedNavigation(url: String): Boolean {
    val uri = try {
        URI(url.trim())
    } catch (_: Exception) {
        return false
    }
    return uri.scheme.equals("https", ignoreCase = true) &&
        uri.host.equals("www.youtube-nocookie.com", ignoreCase = true) &&
        uri.rawPath.orEmpty().startsWith("/embed/")
}

private fun queryParam(query: String?, name: String): String? =
    query?.split('&')?.firstNotNullOfOrNull { pair ->
        val k = pair.substringBefore('=')
        if (URLDecoder.decode(k, "UTF-8") == name) URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8") else null
    }
