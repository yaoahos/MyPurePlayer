package com.yaoahos.mypureplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateChannelTest {

    @Test
    fun defaultChannelIsGitee() {
        assertEquals(UpdateChannel.GITEE, UpdateChannel.fromKey(null))
        assertEquals(UpdateChannel.GITEE, UpdateChannel.fromKey(""))
        assertEquals(UpdateChannel.GITEE, UpdateChannel.fromKey("unknown"))
        assertEquals(UpdateChannel.GITEE, UpdateChannel.fromKey("GITEE"))
    }

    @Test
    fun fromKeyMatchesCaseInsensitively() {
        assertEquals(UpdateChannel.GITHUB, UpdateChannel.fromKey("GitHub"))
    }

    @Test
    fun orderedFromPutsSelectedFirstAndKeepsAllChannels() {
        for (channel in UpdateChannel.entries) {
            val order = UpdateChannel.orderedFrom(channel)
            assertEquals(2, order.size)
            assertEquals(channel, order.first())
            assertEquals(UpdateChannel.entries.toSet(), order.toSet())
        }
    }

    @Test
    fun allowedUrlsCoverAllChannelsAndRejectSpoofing() {
        assertTrue(UpdateChecker.isAllowedUrl("https://api.github.com/repos/yaoahos/MyPurePlayer/releases/latest"))
        assertTrue(UpdateChecker.isAllowedUrl("https://release-assets.githubusercontent.com/foo/MyPurePlayer-1.1.6.apk"))
        assertTrue(UpdateChecker.isAllowedUrl("https://gitee.com/api/v5/repos/yaoahos/MyPurePlayer/releases/latest"))
        assertTrue(UpdateChecker.isAllowedUrl("https://foruda.gitee.com/attach_file/123/MyPurePlayer-1.1.6.apk"))

        assertFalse(UpdateChecker.isAllowedUrl("http://gitee.com/yaoahos/MyPurePlayer"))
        assertFalse(UpdateChecker.isAllowedUrl("https://evil.com/?gitee.com"))
        assertFalse(UpdateChecker.isAllowedUrl("https://evilgitee.com/MyPurePlayer-1.1.6.apk"))
        assertFalse(UpdateChecker.isAllowedUrl("https://evilgithubusercontent.com/x.apk"))
    }
}
