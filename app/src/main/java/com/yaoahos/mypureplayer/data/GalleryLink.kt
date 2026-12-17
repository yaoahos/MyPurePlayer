package com.yaoahos.mypureplayer.data

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.net.Uri
import android.provider.MediaStore

/**
 * 把「被云同步放回来的视频」交给**相册应用**打开，以便在相册里完成真正的删除。
 *
 * ## 关键事实（本机 dumpsys 实测，2026-12-14）
 *
 * 小米相册（`com.miui.gallery`）对外真正接收视频的入口是
 * `com.miui.gallery/.activity.ExternalPhotoPageActivity`，它注册的是：
 *
 * ```
 * Action: "com.android.camera.action.REVIEW"      ← 单条查看，就是这个
 * Scheme: content / file / http / https
 * StaticType: video/mp4, video/3gp, video/mpeg4 …
 * ```
 *
 * 而 `android.intent.action.VIEW` 那一组只接 `vnd.android.cursor.dir/video`
 * （**目录**类型，不是单条视频）。所以：
 *
 *  · 上一版用 `ACTION_VIEW + video/mp4` 打开 → 系统匹配不到相册，
 *    落到「小米视频」，或者退化成相册首页 —— 这正是用户报的
 *    「打开后只是回到相册首页，并不是用相册打开了视频」；
 *  · 正确路径是 **`com.android.camera.action.REVIEW` + content URI + 指定相册包名**。
 *
 * `REVIEW` 不是 CTS 强制项，别的 ROM 可能没注册，所以它是「先探测再用」，
 * 探测不到才退化成相册首页，并且**如实告诉调用方是哪一级**。
 */
object GalleryLink {

    private const val TAG = "GalleryLink"

    /** 单条查看动作：AOSP 老相机沿用下来的事实标准，多数国产相册只认这个 */
    private const val ACTION_REVIEW_LEGACY = "com.android.camera.action.REVIEW"

    enum class Route {
        /** 用相册打开了这条视频（REVIEW 命中相册，最理想） */
        ALBUM_ITEM,

        /** 用别的应用按条目打开了（不是相册，但至少是这条视频） */
        ITEM,

        /** 只打开了相册首页，没有定位到该视频 */
        GALLERY,

        /** 一个都没成功 */
        NONE,
    }

    /**
     * 一个能接收该视频的**相册类**应用。
     *
     * 只列出相册：用户点这个入口的目的就是去相册删掉它，把 MX 播放器、
     * 转文字工具之类的应用也列出来只是噪音（上一版列了 4~6 个，
     * 用户原话「可选应用也太多，只筛选相册应用就行」）。
     */
    data class AlbumApp(
        val label: String,
        val packageName: String,
        /** 该应用是否注册了单条 REVIEW（能直接打开那一条，否则只能开首页） */
        val supportsItem: Boolean,
    )

    // ------------------------------------------------------------------
    // 打开
    // ------------------------------------------------------------------

    /**
     * 用**指定相册**打开这条视频。
     *
     * @param mediaUri    该视频的 `content://media/...`；为空表示媒体库还没收录，
     *                    这时只能打开相册首页。
     * @param packageName 用户选定的相册包名；null 表示自动挑一个最合适的。
     * @return 实际走通的级别 —— 调用方据此决定提示文案，**不能一律说「已打开视频」**。
     */
    fun openInAlbum(
        context: Context,
        mediaUri: String?,
        mime: String?,
        packageName: String? = null,
    ): Route {
        val app = packageName ?: preferredAlbum(context, mime)?.packageName
        // ① 指定了相册且它注册了 REVIEW：直接单条打开
        if (app != null && mediaUri != null && startReview(context, mediaUri, mime, app)) {
            return Route.ALBUM_ITEM
        }
        // ② 没指定相册（或指定的不支持）：交给系统自己挑 REVIEW 的处理者
        if (mediaUri != null && startReview(context, mediaUri, mime, null)) {
            return Route.ALBUM_ITEM
        }
        // ③ 退化成相册首页（指定了哪个应用就开哪个）
        if (openGalleryHome(context, app)) return Route.GALLERY
        return Route.NONE
    }

    /**
     * 打开「这条视频」，不限定相册。
     *
     * 顺序：先试相册的单条 REVIEW（这是用户最可能想要的目的地），再试通用 VIEW，
     * 最后才是相册首页。
     */
    fun open(context: Context, mediaUri: String?, mime: String? = null): Route {
        if (openInAlbum(context, mediaUri, mime, preferredAlbum(context, mime)?.packageName) ==
            Route.ALBUM_ITEM
        ) {
            return Route.ALBUM_ITEM
        }
        if (mediaUri != null && startView(context, mediaUri, mime, null)) return Route.ITEM
        if (openGalleryHome(context, null)) return Route.GALLERY
        return Route.NONE
    }

    /**
     * 用**指定的应用**打开（用户在「打开方式」里选定的那个）。
     *
     * 内部先试 REVIEW（这才是相册能吃到的动作），失败再试 VIEW，都不行就开该应用首页 ——
     * 因为相册的 VIEW 只接目录类型，光用 VIEW 打不开「那一条视频」。
     */
    fun openWith(context: Context, mediaUri: String?, mime: String?, packageName: String): Route {
        if (mediaUri != null && startReview(context, mediaUri, mime, packageName)) {
            return Route.ALBUM_ITEM
        }
        if (mediaUri != null && startView(context, mediaUri, mime, packageName)) {
            return Route.ITEM
        }
        if (openGalleryHome(context, packageName)) return Route.GALLERY
        return Route.NONE
    }

    /**
     * `com.android.camera.action.REVIEW`（必要时 `MediaStore.ACTION_REVIEW`）。
     *
     * @param target 指定包名则只往那个应用送；null 表示让系统挑
     */
    private fun startReview(context: Context, uri: String, mime: String?, target: String?): Boolean {
        if (!uri.startsWith("content://")) return false
        val actions = buildList {
            add(ACTION_REVIEW_LEGACY)
            // MediaStore.ACTION_REVIEW 是 API 29 常量，低版本引用会崩
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                add(MediaStore.ACTION_REVIEW)
            }
        }
        for (action in actions) {
            val ok = runCatching {
                val parsed = Uri.parse(uri)
                val intent = Intent(action).apply {
                    setDataAndType(parsed, mime ?: MediaStore.Video.Media.CONTENT_TYPE)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    clipData = ClipData.newRawUri("", parsed)
                    if (target != null) setPackage(target)
                }
                context.startActivity(intent)
                true
            }.getOrElse { false }
            if (ok) return true
        }
        android.util.Log.d(TAG, "REVIEW 未能启动 uri=$uri target=$target")
        return false
    }

    /** 通用 `ACTION_VIEW`，可指定包名 */
    private fun startView(context: Context, uri: String, mime: String?, target: String?): Boolean =
        runCatching {
            val parsed = Uri.parse(uri)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(parsed, mime ?: MediaStore.Video.Media.CONTENT_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                clipData = ClipData.newRawUri("", parsed)
                if (target != null) setPackage(target)
            }
            context.startActivity(intent)
            true
        }.getOrElse { false }

    /** 相册首页：`ACTION_MAIN` + `CATEGORY_APP_GALLERY` */
    private fun openGalleryHome(context: Context, target: String?): Boolean {
        val base = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_GALLERY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .let { if (target != null) it.setPackage(target) else it }
        return runCatching { context.startActivity(base); true }.getOrDefault(false)
    }

    // ------------------------------------------------------------------
    // 探测
    // ------------------------------------------------------------------

    /**
     * 这台设备上所有**相册类**应用。
     *
     * 判定方式：按 REVIEW 与 `CATEGORY_APP_GALLERY` 两类特征去探测，再按包名/名称
     * 里的相册关键词过滤 —— 目的只有一个：只给用户看「相册」，不混进播放器和
     * 转码工具。每条都带 [AlbumApp.supportsItem]：注册了 REVIEW 的才能直接打开
     * 那一条，否则只能开首页，调用方据此决定说法。
     */
    fun albumApps(context: Context, mime: String?): List<AlbumApp> = runCatching {
        val pm = context.packageManager
        val type = mime ?: MediaStore.Video.Media.CONTENT_TYPE
        val supportsItem = HashSet<String>()

        // 用 REVIEW 探测「能单条打开视频」的应用
        val reviewIntents = buildList {
            add(Intent(ACTION_REVIEW_LEGACY).apply { setDataAndType(DUMMY_URI, type) })
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                add(Intent(MediaStore.ACTION_REVIEW).apply { setDataAndType(DUMMY_URI, type) })
            }
        }
        val reviewInfos: List<ResolveInfo> = reviewIntents.flatMap {
            runCatching { pm.queryIntentActivities(it, 0) }.getOrDefault(emptyList())
        }.onEach { supportsItem.add(it.activityInfo.packageName) }

        // 用相册首页探测「相册类应用」（有些相册不注册 REVIEW）
        val homeInfos: List<ResolveInfo> = runCatching {
            pm.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY),
                0,
            )
        }.getOrDefault(emptyList())

        (reviewInfos + homeInfos)
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = runCatching { info.loadLabel(pm).toString() }.getOrNull()
                    ?.ifBlank { null } ?: pkg
                AlbumApp(label, pkg, pkg in supportsItem)
            }
            .filter { isAlbumLike(it.packageName, it.label) }
            .distinctBy { it.packageName }
            // 能单条打开的排前面：点进去就能看到那条，体验最好
            .sortedByDescending { it.supportsItem }
    }.getOrDefault(emptyList())

    /** 最可能想用的那个相册：优先能单条 REVIEW 的 */
    fun preferredAlbum(context: Context, mime: String?): AlbumApp? {
        val apps = albumApps(context, mime)
        return apps.firstOrNull { it.supportsItem } ?: apps.firstOrNull()
    }

    /**
     * 包名/名称是否看起来像相册。
     *
     * 关键词覆盖：gallery / photos / 相册 / 图库 / album / mediaviewer。
     * `documentsui`（文件管理）不算 —— 它不是相册，列出来只会让用户更迷惑。
     */
    private fun isAlbumLike(pkg: String, label: String): Boolean {
        val s = (pkg + " " + label).lowercase()
        val keys = listOf("gallery", "photos", "相册", "图库", "album", "mediaviewer")
        return keys.any { s.contains(it) }
    }

    /**
     * 设备上是否**可能**有能响应该视频的相册/播放器。
     *
     * 只用于提示前判断「值不值得给这个按钮」：拿不到就说明这台机器上
     * 一个处理者都没有，按钮点了必然失败，别让用户白点。
     */
    fun canOpen(context: Context, mime: String?): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            type = mime ?: MediaStore.Video.Media.CONTENT_TYPE
        }
        context.packageManager.resolveActivity(intent, 0) != null
    }.getOrDefault(false)

    /** 探测用的占位 URI：只是为了让 queryIntentActivities 能匹配 MIME */
    private val DUMMY_URI: Uri = Uri.parse("content://media/external/video/media/1")
}
