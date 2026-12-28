package com.yaoahos.mypureplayer.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenScanPolicyTest {

    private val pkg = "com.yaoahos.mypureplayer"

    @Test
    fun excludesTrashAndVaultEvenWhenHiddenScanEnabled() {
        assertTrue(HiddenScanPolicy.excludedPath("/storage/emulated/0/Android/media/$pkg/.trash/abc.trash", pkg))
        assertTrue(HiddenScanPolicy.excludedPath("/storage/emulated/0/Android/media/$pkg/trash/old.mp4", pkg))
        assertTrue(HiddenScanPolicy.excludedPath("/storage/emulated/0/Android/media/$pkg/.vault/abc.vault", pkg))
        assertTrue(HiddenScanPolicy.excludedPath("/storage/emulated/0/.trash/secret.mp4", pkg))
        assertTrue(HiddenScanPolicy.excludedPath("/storage/emulated/0/.vault/secret.mp4", pkg))
        // Xiaomi 的 .globalTrash 只是普通点开头目录，未要求排除
        assertFalse(HiddenScanPolicy.excludedPath("/storage/emulated/0/DCIM/.globalTrash/secret.mp4", pkg))
    }

    @Test
    fun excludesSystemAndAppPrivateDirs() {
        assertTrue(HiddenScanPolicy.excludedPath("/storage/emulated/0/Android/data/com.foo/files/a.mp4", pkg))
        assertTrue(HiddenScanPolicy.excludedPath("/storage/emulated/0/Android/obb/com.foo/a.mp4", pkg))
        assertTrue(HiddenScanPolicy.excludedPath("/storage/sdcard1/LOST.DIR/a.mp4", pkg))
    }

    @Test
    fun hiddenFileAndFolderChecksAreIndependent() {
        assertTrue(HiddenScanPolicy.isHiddenFileName(".secret.mp4"))
        assertFalse(HiddenScanPolicy.isHiddenFileName("movie.mp4"))
        assertTrue(HiddenScanPolicy.isDotHiddenFolder(java.io.File("/storage/emulated/0/.hidden")))
        assertFalse(HiddenScanPolicy.isDotHiddenFolder(java.io.File("/storage/emulated/0/Movies")))
    }

    @Test
    fun keepsNormalHiddenVideosAndRejectsVisibleDirs() {
        val hidden = "/storage/emulated/0/.hidden/movie.mkv"
        assertFalse(HiddenScanPolicy.excludedPath(hidden, pkg))
        assertTrue(HiddenScanPolicy.isHiddenPath(hidden))

        val nested = "/storage/emulated/0/.hidden/season/episode.mp4"
        assertFalse(HiddenScanPolicy.excludedPath(nested, pkg))
        assertTrue(HiddenScanPolicy.isHiddenPath(nested))

        // 正常文件夹中的隐藏视频
        val dotFile = "/storage/emulated/0/Movies/.secret.mp4"
        assertFalse(HiddenScanPolicy.excludedPath(dotFile, pkg))
        assertTrue(HiddenScanPolicy.isHiddenPath(dotFile))

        val visible = "/storage/emulated/0/Movies/movie.mp4"
        assertFalse(HiddenScanPolicy.excludedPath(visible, pkg))
        assertFalse(HiddenScanPolicy.isHiddenPath(visible))
    }

    @Test
    fun nomediaAndDotHiddenAreDistinctCriteria() {
        val dir = java.io.File.createTempFile("nomedia-test", "")
        try {
            assertTrue(dir.delete())
            assertTrue(dir.mkdirs())
            assertFalse(HiddenScanPolicy.hasNomedia(dir))
            assertTrue(java.io.File(dir, ".nomedia").createNewFile())
            assertTrue(HiddenScanPolicy.hasNomedia(dir))
            assertFalse(HiddenScanPolicy.isDotHiddenFolder(dir))
            assertFalse(HiddenScanPolicy.isHiddenFileName(dir.name))
        } finally {
            dir.deleteRecursively()
        }
        val dotDir = java.io.File(dir.parentFile, ".hidden-dir")
        assertTrue(HiddenScanPolicy.isDotHiddenFolder(dotDir))
    }
}
