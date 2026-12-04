package com.yaoahos.mypureplayer.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.GlMatrixTransformation

/**
 * 画面水平镜像（矩阵**可变**）。
 *
 * 为什么不能用 `videoSurfaceView.scaleX = -1`：SurfaceView 的
 * `onSetSurfacePositionAndScale()` 只把「位置 + 正缩放」写进 SurfaceControl
 * （`setMatrix(postScaleX, 0, 0, postScaleY)`，旋转/斜切分量写死为 0），
 * 也从不读 View 的 `getMatrix()` —— 负缩放只会把挖洞矩形翻过去，画面本身不动。
 * 所以镜像必须发生在渲染端：给 ExoPlayer 挂一条 GL 矩阵变换，把 x 轴取反。
 *
 * 关键设计：[mirrored] 是 `@Volatile` 字段，而 [getGlMatrixArray] 由 GL 线程**逐帧**
 * 调用。效果对象只在渲染器建 video sink 时被取走一次，但矩阵每帧都重新读 ——
 * 于是「链路建好之后，开关镜像只是改一个字段」，当帧生效，不用 stop() + 重开媒体。
 *
 * 关闭状态返回恒等矩阵，而不是把效果列表换成空：效果列表一旦变短/清空，
 * 视频 sink 就要重建，而重建只发生在 prepare。
 */
@OptIn(UnstableApi::class)
class MirrorEffect : GlMatrixTransformation {

    @Volatile
    var mirrored: Boolean = false

    /** 列主序 4x4：开启时 x 轴乘 -1，其余恒等 */
    private val mirrorMatrix = floatArrayOf(
        -1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f,
    )

    private val identityMatrix = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f,
    )

    override fun getGlMatrixArray(presentationTimeUs: Long): FloatArray =
        if (mirrored) mirrorMatrix else identityMatrix
}
