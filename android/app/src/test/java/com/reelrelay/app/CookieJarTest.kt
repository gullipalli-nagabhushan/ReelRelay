package com.reelrelay.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CookieJarTest {

    @Test
    fun `instagram facebook and youtube domains route to their own jars`() {
        assertEquals(
            CookieStore.PLATFORM_INSTAGRAM,
            cookiePlatformForDomain(".instagram.com"),
        )
        assertEquals(
            CookieStore.PLATFORM_INSTAGRAM,
            cookiePlatformForDomain("www.instagram.com"),
        )
        assertEquals(
            CookieStore.PLATFORM_FACEBOOK,
            cookiePlatformForDomain("m.facebook.com"),
        )
        assertEquals(
            CookieStore.PLATFORM_FACEBOOK,
            cookiePlatformForDomain("fb.watch"),
        )
        assertEquals(
            CookieStore.PLATFORM_YOUTUBE,
            cookiePlatformForDomain("youtube.com"),
        )
        assertEquals(
            CookieStore.PLATFORM_YOUTUBE,
            cookiePlatformForDomain(".youtube.com"),
        )
        assertEquals(
            CookieStore.PLATFORM_YOUTUBE,
            cookiePlatformForDomain("www.youtube.com"),
        )
        assertEquals(
            CookieStore.PLATFORM_YOUTUBE,
            cookiePlatformForDomain("youtu.be"),
        )
        assertEquals(
            CookieStore.PLATFORM_YOUTUBE,
            cookiePlatformForDomain(".google.com"),
        )
        assertNull(cookiePlatformForDomain(""))
    }

    @Test
    fun `a link picks the jar for its own site`() {
        assertEquals(
            CookieStore.PLATFORM_INSTAGRAM,
            cookiePlatformForUrl("https://www.instagram.com/reel/abc/"),
        )
        assertEquals(
            CookieStore.PLATFORM_FACEBOOK,
            cookiePlatformForUrl("https://fb.watch/abc/"),
        )
        assertEquals(
            CookieStore.PLATFORM_FACEBOOK,
            cookiePlatformForUrl("https://www.facebook.com/watch?v=1"),
        )
        assertEquals(
            CookieStore.PLATFORM_YOUTUBE,
            cookiePlatformForUrl("https://www.youtube.com/watch?v=abc"),
        )
        assertEquals(
            CookieStore.PLATFORM_YOUTUBE,
            cookiePlatformForUrl("https://youtu.be/abc"),
        )
        assertNull(cookiePlatformForUrl("not a url"))
    }

    @Test
    fun `netscape lines are classified by their domain`() {
        assertEquals(
            CookieStore.PLATFORM_INSTAGRAM,
            cookieLinePlatform(
                "#HttpOnly_.instagram.com\tTRUE\t/\tTRUE\t0\tsessionid\tvalue"
            ),
        )
        assertEquals(
            CookieStore.PLATFORM_FACEBOOK,
            cookieLinePlatform(
                ".facebook.com\tTRUE\t/\tTRUE\t0\tc_user\t123"
            ),
        )
        assertEquals(
            CookieStore.PLATFORM_YOUTUBE,
            cookieLinePlatform(
                ".youtube.com\tTRUE\t/\tTRUE\t0\tSID\tx"
            ),
        )
        assertEquals(
            CookieStore.PLATFORM_YOUTUBE,
            cookieLinePlatform(
                "#HttpOnly_.google.com\tTRUE\t/\tTRUE\t0\tSAPISID\ty"
            ),
        )
        assertNull(cookieLinePlatform("# Netscape HTTP Cookie File"))
        assertNull(cookieLinePlatform(""))
    }
}
