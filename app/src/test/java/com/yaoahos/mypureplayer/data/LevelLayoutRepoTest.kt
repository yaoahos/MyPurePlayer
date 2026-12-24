package com.yaoahos.mypureplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 逐层排列排序的键生成与默认值约定 */
class LevelLayoutRepoTest {

    @Test
    fun localKeys_separateRootAndFolders() {
        assertEquals("local:root", LevelLayoutRepo.localKey(null))
        assertEquals("local:root", LevelLayoutRepo.localKey(""))
        val a = LevelLayoutRepo.localKey("12345")
        val b = LevelLayoutRepo.localKey("67890")
        assertEquals("local:12345", a)
        assertNotEquals(a, b)
    }

    @Test
    fun smbKeys_includeServerAndFolder() {
        val root = LevelLayoutRepo.smbKey(7L, "smb://192.168.31.10/Media/")
        val child = LevelLayoutRepo.smbKey(7L, "smb://192.168.31.10/media/剧集/")
        val otherServer = LevelLayoutRepo.smbKey(8L, "smb://192.168.31.10/Media/")
        assertEquals("smb:7:Media/", root)
        assertEquals("smb:7:media/剧集", child)
        assertNotEquals(root, child)
        assertNotEquals(root, otherServer)
        // 不同主机但同共享/路径：层级键不含 host，改服务器地址后仍对得上
        assertEquals(root, LevelLayoutRepo.smbKey(7L, "smb://192.168.31.20/Media"))
    }

    @Test
    fun layoutDefaults_matchAppSettingsDefaults() {
        val d = AppSettings()
        assertEquals(d.networkGrid, LayoutDefaults.NETWORK_GRID)
        assertEquals(d.networkSort, LayoutDefaults.NETWORK_SORT)
        assertEquals(d.networkAscending, LayoutDefaults.NETWORK_ASCENDING)
        assertEquals(d.smbBrowserGrid, LayoutDefaults.SMB_GRID)
        assertEquals(d.smbBrowserSort, LayoutDefaults.SMB_SORT)
        assertEquals(d.smbBrowserAscending, LayoutDefaults.SMB_ASCENDING)
        assertEquals(d.localGrid, LayoutDefaults.LOCAL_GRID)
        assertEquals(d.localSort, LayoutDefaults.LOCAL_SORT)
        assertEquals(d.localAscending, LayoutDefaults.LOCAL_ASCENDING)
        assertEquals(d.localBrowseMode, LayoutDefaults.LOCAL_BROWSE_MODE)
        assertEquals(d.trashGrid, LayoutDefaults.TRASH_GRID)
        assertEquals(d.trashSort, LayoutDefaults.TRASH_SORT)
        assertEquals(d.trashAscending, LayoutDefaults.TRASH_ASCENDING)
        assertEquals(d.vaultGrid, LayoutDefaults.VAULT_GRID)
        assertEquals(d.vaultSort, LayoutDefaults.VAULT_SORT)
        assertEquals(d.vaultAscending, LayoutDefaults.VAULT_ASCENDING)
        assertEquals(d.historyGrid, LayoutDefaults.HISTORY_GRID)
        assertEquals(d.historySort, LayoutDefaults.HISTORY_SORT)
        assertEquals(d.historyAscending, LayoutDefaults.HISTORY_ASCENDING)
        assertEquals(d.playlistGrid, LayoutDefaults.PLAYLIST_GRID)
        assertEquals(d.playlistSort, LayoutDefaults.PLAYLIST_SORT)
        assertEquals(d.playlistAscending, LayoutDefaults.PLAYLIST_ASCENDING)
    }

    @Test
    fun backupDefaults_includeLayoutSwitch() {
        assertEquals(true, ConfigBackup.BackupSettings().layoutAllLevels)
        assertEquals(50, SubtitleDefaults.BITMAP_BRIGHTNESS)
        assertEquals(50, ConfigBackup.BackupSettings().subtitleBitmapBrightness)
    }
}

/** 逐层覆盖与配置备份的往返：开关关闭模式下换设备恢复也不能丢 */
class LevelLayoutBackupTest {

    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun payload_roundTripsLevelLayouts() {
        val payload = ConfigBackup.Payload(
            settings = ConfigBackup.BackupSettings(layoutAllLevels = false),
            levelLayouts = mapOf(
                "local:root" to LevelLayout(grid = false, sort = "SIZE", ascending = true, browseMode = 2),
                "local:123" to LevelLayout(grid = true, sort = "NAME", ascending = false, browseMode = null),
                "smb:7:Media/剧集" to LevelLayout(grid = false, sort = "DATE", ascending = false),
                "playlist:pl-a" to LevelLayout(grid = true, sort = "DURATION", ascending = true),
            ),
        )
        val text = json.encodeToString(ConfigBackup.Payload.serializer(), payload)
        val decoded = json.decodeFromString(ConfigBackup.Payload.serializer(), text)
        assertEquals(payload.levelLayouts, decoded.levelLayouts)
        assertEquals(false, decoded.settings?.layoutAllLevels)
    }

    @Test
    fun oldPayloadWithoutLevelLayouts_defaultsToEmpty() {
        val old = """{"app":"MyPurePlayer","schema":2,"settings":{"layoutAllLevels":false}}"""
        val decoded = json.decodeFromString(ConfigBackup.Payload.serializer(), old)
        assertEquals(emptyMap<String, LevelLayout>(), decoded.levelLayouts)
    }

    @Test
    fun payloadDefaults_haveEmptyLevelLayoutsAndNewSchema() {
        val p = ConfigBackup.Payload()
        assertEquals(emptyMap<String, LevelLayout>(), p.levelLayouts)
        assertEquals(3, ConfigBackup.SCHEMA)
        assertEquals(3, p.schema)
    }
}
