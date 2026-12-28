package com.yaoahos.mypureplayer.data

import java.io.File

/**
 * 隐藏视频补充扫描的目录策略。
 *
 * 隐藏目录与隐藏文件由 MediaStore 排除，只能文件遍历；但应用自身与系统的私有
 * 回收类目录同样在点开头目录里，必须在入口硬性排除，绝不暴露到普通视频列表。
 */
internal object HiddenScanPolicy {

    /** 路径是否命中回收站、保险箱、系统回收目录、应用私有目录或系统残留目录 */
    fun excludedPath(rawPath: String, packageName: String): Boolean {
        val path = rawPath.replace('\\', '/')
        if (path.contains("/Android/data") || path.contains("/Android/obb")) return true
        if (path.contains("/Android/media/$packageName/")) return true
        return path.split('/').any { it in EXCLUDED_SEGMENTS }
    }

    /** 文件名是否以「.」开头（隐藏文件） */
    fun isHiddenFileName(name: String): Boolean = name.length > 1 && name.startsWith(".")

    /** 目录是否含 .nomedia 标记（MediaStore 因此忽略该目录中的媒体） */
    fun hasNomedia(dir: File): Boolean =
        runCatching { File(dir, ".nomedia").exists() }.getOrDefault(false)

    /** 目录是否属于「.」开头的隐藏文件夹 */
    fun isDotHiddenFolder(dir: File): Boolean = isHiddenFileName(dir.name)

    /** 路径中是否存在隐藏目录或以点开头的隐藏文件（含最后一段文件名） */
    fun isHiddenPath(rawPath: String): Boolean =
        rawPath.replace('\\', '/').split('/').any { isHiddenFileName(it) }

    /** 与 TrashRepo.DATA_DIR / LEGACY_DATA_DIR、VaultRepo.HIDDEN_DIR 及系统残留目录保持一致 */
    private val EXCLUDED_SEGMENTS = setOf(
        ".trash", "trash", ".vault", "LOST.DIR", "\$RECYCLE.BIN",
    )
}
