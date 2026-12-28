# ---------------------------------------------------------------- 发布日志
# release 裁掉调试日志：保留 w/e 便于线上排障，去掉 v/d/i 与其字符串拼接。
# v/d 里带媒体文件路径、SMB 地址、投屏流地址等隐私信息；isLoggable 一并裁掉。
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int isLoggable(...);
}

# ---------------------------------------------------------------- WorkManager / Room
# 自动备份用 WorkManager 持久化任务，它内部用 Room 建库。Room 在运行时通过反射
# 调用生成的 WorkDatabase_Impl 无参构造；R8 会把这个构造改名或裁掉，表现是
# 应用一启动就崩：NoSuchMethodException: androidx.work.impl.WorkDatabase_Impl.<init> []
# （debug 不混淆所以看不出来，只有 release 包会遇到）。
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keepnames class * extends androidx.room.RoomDatabase

# ---------------------------------------------------------------- libass / Media3
# ---------------------------------------------------------------- Media3 Extractor
# **必须整包保活容器解析器**（2026-12-13 实测，m2ts 播放失败的直接原因）。
#
# 现象：.m2ts 起播即报
#   `None of the available extractors (...) could read the stream`
# 把 release APK 的 dex 拆出来搜 `androidx/media3/extractor/ts` —— **0 命中**。
# 也就是说 TsExtractor 整块被 R8 裁掉了。
#
# 为什么会被裁：DefaultExtractorsFactory 里是一长串
#   `new TsExtractor(...)` / `new MatroskaExtractor(...)` 的「试一遍，不行换下一个」，
# 这个文件从来没被真正喂过 TS，R8 的静态可达性分析判定这些分支走不到，全部删掉。
# 代价很隐蔽：mkv/mp4 一切正常，只有 m2ts/ts 这一个容器「点了播放就报源错误」。
#
# 整包保活而不是逐个点名：Media3 每个版本都会增删 extractor，逐个列会漏。
-keep class androidx.media3.extractor.** { *; }
-dontwarn androidx.media3.extractor.**

# ---------------------------------------------------------------- FFmpeg 解码器扩展
#
# 自建 AAR（libs/media3-ffmpeg-decoder-min.aar）：音频解码器 + 视频解码器。
#
# **视频这一半原来一直被裁掉**（2026-13 才发现）：`ExperimentalFfmpegVideoRenderer`
# 只在「软解」分支里被 new，而软解又是默认不走的路径 —— R8 判定它不可达就删了，
# 于是用户切到「软件解码」时，实际用的仍是系统 softwareOnly 解码器，
# 对 10bit DoVi 一样绿屏。现象就是「硬解软解都打不开」。
#
# `FfmpegLibrary` 靠 JNI 的 `Java_..._FfmpegLibrary_*` 绑定 native 方法，
# 类名/方法名被混淆就会 UnsatisfiedLinkError。
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keepclasseswithmembernames class androidx.media3.decoder.ffmpeg.** {
    native <methods>;
}
-dontwarn androidx.media3.decoder.ffmpeg.**

# libass 的 JNI 绑定（ass-kt / ass-media）按类名/方法名查找 native 方法，不能被裁剪
-keep class io.github.peerless2012.ass.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
-dontwarn io.github.peerless2012.ass.**

# ---------------------------------------------------------------- smbj
# 传输层、认证器与协议扩展通过反射/工厂实例化，整包保活最稳。
-keep class com.hierynomus.** { *; }
# 事件总线 mbassador 的真实包名是 net.engio.mbassy（artifact 叫 mbassador）。
# 它按「构造函数参数类型」反射找订阅方法所需的对象，混淆后会抛
# NoSuchMethodException: <混淆名>.<init>，表现为一进共享目录就报连接失败。
-keep class net.engio.mbassy.** { *; }
-dontwarn com.hierynomus.**
-dontwarn net.engio.mbassy.**
-dontwarn javax.naming.**
-dontwarn org.slf4j.**
# mbassador 带一个可选的 JSR-341 表达式过滤模块，Android 上没有 javax.el。
# smbj 只用它的普通订阅，这部分类不会被调用。
-dontwarn javax.el.**

# smbj 用 BouncyCastle 的轻量 API 算 NTLM 散列与 AES-CMAC 签名。
# 这些算法由工厂按字符串挑选，R8 看不到直接引用；不保活会重演 jcifs 时代的老问题：
#   release 包填了账号密码就认证失败，debug（不混淆）却一切正常。
-keep class org.bouncycastle.crypto.digests.** { *; }
-keep class org.bouncycastle.crypto.macs.** { *; }
-keep class org.bouncycastle.crypto.engines.** { *; }
-keep class org.bouncycastle.crypto.params.** { *; }
-dontwarn org.bouncycastle.**

# ---------------------------------------------------------------- 序列化与数据模型
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}
# 只保留真正参与 JSON 序列化的数据模型，不再整包 keep（原先 -keep data.** 把
# Crypto/SmbClient/Repo 等实现类全量保活，dex 白白膨胀）。serializer 由下面
# 的 **$$serializer 规则单独覆盖。
-keep class com.yaoahos.mypureplayer.data.VideoItem { *; }
-keep class com.yaoahos.mypureplayer.data.SmbServer { *; }
-keep class com.yaoahos.mypureplayer.data.StreamItem { *; }
-keep class com.yaoahos.mypureplayer.data.HistoryEntry { *; }
-keep class com.yaoahos.mypureplayer.data.TrashEntry { *; }
-keep class com.yaoahos.mypureplayer.data.VaultEntry { *; }
-keep class com.yaoahos.mypureplayer.data.VaultConfig { *; }
-keep class com.yaoahos.mypureplayer.data.MediaSource { *; }

# ---------------------------------------------------------------- FFmpeg 缩略图软解
# 原生 `ffmpeg_hevc_jni.cpp` 通过 GetStaticMethodID 回调两个 Kotlin 方法：
#   · acceptArgb([III)Z —— 逐个候选帧交给 Kotlin 的 frameScore 终审
#   · judgeFrame / frameScore —— 被 acceptArgb 调用
# 名字被混淆或整段被裁掉都会让回调静默失效（退回纯 native 判据，两套标准又开始打架）。
-keep class com.yaoahos.mypureplayer.media.FfmpegFrame {
    public static boolean acceptArgb(int[], int, int);
    native <methods>;
}
-keep class com.yaoahos.mypureplayer.media.Thumbnails {
    *** judgeFrame(android.graphics.Bitmap);
}
-keepclassmembers class com.yaoahos.mypureplayer.media.Thumbnails {
    *** judgeFrame(android.graphics.Bitmap);
}
-keepclasseswithmembernames class com.yaoahos.mypureplayer.media.FfmpegFrame {
    native <methods>;
}
