package com.mardous.booming.data.remote

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class DownloadCandidate(
    val url: String,
    val usingMirror: Boolean,
)

internal class GitHubMirrorResolver(
    private val mirrorPrefixes: List<String> = DEFAULT_MIRRORS,
) {
    fun resolve(primaryUrl: String): List<DownloadCandidate> {
        val parsed = primaryUrl.trim().toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid download URL: $primaryUrl")
        require(parsed.isHttps) { "Download URL must use HTTPS: $primaryUrl" }

        val canonical = parsed.toString()
        val candidates = mutableListOf(DownloadCandidate(canonical, usingMirror = false))
        if (parsed.host.equals("github.com", ignoreCase = true) ||
            parsed.host.equals("www.github.com", ignoreCase = true)
        ) {
            for (prefix in mirrorPrefixes) {
                candidates += DownloadCandidate("$prefix$canonical", usingMirror = true)
            }
        }
        return candidates
    }

    companion object {
        val DEFAULT_MIRRORS = listOf(
            "https://ghfast.top/",
            "https://gh-proxy.com/",
            "https://ghgo.de5.net/",
            "https://ghproxy.net/",
        )
    }
}