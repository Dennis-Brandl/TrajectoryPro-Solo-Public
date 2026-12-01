package com.trajectorypro.solo.formkit

import com.trajectorypro.solo.formkit.media.isAllowedEmbedNavigation
import com.trajectorypro.solo.formkit.media.youtubeEmbedUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class YouTubeTest {
    private val embed = "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"

    @Test
    fun `every common YouTube URL shape gives the nocookie embed`() {
        for (url in listOf(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtube.com/watch?v=dQw4w9WgXcQ&t=42s",
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ?si=abc123",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/embed/dQw4w9WgXcQ",
            "https://www.youtube.com/live/dQw4w9WgXcQ",
            "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ",
        )) assertEquals(embed, youtubeEmbedUrl(url), url)
    }

    @Test
    fun `non-YouTube and non-URL sources give null`() {
        for (url in listOf(
            "https://example.com/c.mp4",
            "https://vimeo.com/12345",
            "not a url",
            "https://www.youtube.com/feed/subscriptions",
            "https://notyoutube.com/watch?v=dQw4w9WgXcQ",
        )) assertNull(youtubeEmbedUrl(url), url)
    }

    @Test
    fun `an id shorter than six characters gives null`() {
        assertNull(youtubeEmbedUrl("https://www.youtube.com/watch?v=abcde"))
        assertNull(youtubeEmbedUrl("https://youtu.be/abcde"))
    }

    @Test
    fun `the embed WebView may only stay on the nocookie embed`() {
        assertTrue(isAllowedEmbedNavigation(embed))
        assertTrue(isAllowedEmbedNavigation("$embed?rel=0&origin=https%3A%2F%2Fx"))
        for (url in listOf(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://example.com",
            "https://www.youtube-nocookie.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube-nocookie.com.evil.com/embed/dQw4w9WgXcQ",
            "http://www.youtube-nocookie.com/embed/dQw4w9WgXcQ",
            "javascript:alert(1)",
            "intent://scan/#Intent;end",
            "not a url",
            "",
        )) assertFalse(isAllowedEmbedNavigation(url), url)
    }
}
