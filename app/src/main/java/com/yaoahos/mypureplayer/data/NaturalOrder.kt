package com.yaoahos.mypureplayer.data

import android.icu.text.Collator
import java.util.Locale

/**
 * 名字的自然顺序：数字段按数值比，中文按拼音比，其余按字符比（忽略大小写）。
 *
 * 为什么必须有它：纯字典序下 `第10集` 排在 `第1集` **前面** —— 两个串比到
 * 第 2 个字符时一个是 `0`、一个是 `集`，而 `0`（48）比 `集`（>128）小。
 * 同一个坑还有 `EP10` / `EP1`、`02 集` / `2 集`。剧集、番剧、课程视频
 * 几乎全是这种命名，用户看到的就是「10、11、12 跑到 1 前面去了」。
 *
 * 中文以前直接比 Unicode 码点（`隐` U+9690 > `警` U+8B66），所以「隐秘的角落」
 * 排在「警察」后面，完全不符合查片习惯。改用 `zh_CN` 的 ICU Collator 按拼音比。
 * 注意不能用桌面 JDK 的 `java.text.Collator` 结果推断 Android：Windows 上它接近码点序，
 * Android 底层是 ICU，才是真正的拼音序（`阿里巴巴/爱奇艺/北京/重庆/…`）。
 *
 * 实现上不引外部库：逐字符扫，遇到两边都是数字就把整段数字取出来按
 * 「先比位数、再比字典序」当数值比（避免大数溢出）；中文等非 ASCII 字符交给
 * ICU Collator 按拼音比；其余 ASCII 字符统一转小写比较。
 *
 * Collator 非线程安全，用 ThreadLocal 保证列表排序在多个协程/线程上都不串。
 */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int = naturalCompare(a, b)
}

/** `zh_CN` 排序规则 = 拼音序；Collator 非线程安全，逐线程一个实例 */
private val pinyinCollator: ThreadLocal<Collator> = ThreadLocal.withInitial {
    Collator.getInstance(Locale.CHINA).apply { strength = Collator.TERTIARY }
}

/** 见 [NaturalOrder]；为空串时排在非空串之前 */
fun naturalCompare(a: String, b: String): Int {
    var i = 0
    var j = 0
    val la = a.length
    val lb = b.length
    val collator = pinyinCollator.get()
    while (i < la && j < lb) {
        val ca = a[i]
        val cb = b[j]
        if (ca.isDigit() && cb.isDigit()) {
            // 取两边的数字段（允许前导 0，比较时忽略）
            var iEnd = i
            while (iEnd < la && a[iEnd].isDigit()) iEnd++
            var jEnd = j
            while (jEnd < lb && b[jEnd].isDigit()) jEnd++
            var iStart = i
            while (iStart < iEnd - 1 && a[iStart] == '0') iStart++
            var jStart = j
            while (jStart < jEnd - 1 && b[jStart] == '0') jStart++
            val lenA = iEnd - iStart
            val lenB = jEnd - jStart
            if (lenA != lenB) return lenA - lenB
            for (k in 0 until lenA) {
                val d = a[iStart + k] - b[jStart + k]
                if (d != 0) return d
            }
            i = iEnd
            j = jEnd
            continue
        }
        val lca = ca.lowercaseChar()
        val lcb = cb.lowercaseChar()
        if (lca != lcb) {
            // 只要有一个是非 ASCII（中文/全角/假名），按 ICU 拼音规则比；
            // 两边都是 ASCII 时保持原来的码点比较，避免改变英文/符号的既有顺序。
            val cmp = if (lca.code > 127 || lcb.code > 127) {
                collator.compare(lca.toString(), lcb.toString())
            } else {
                lca - lcb
            }
            if (cmp != 0) return cmp
        }
        i++
        j++
    }
    // 前缀关系：短的在前（`第1集` 与 `第1集 花絮`）
    return (la - i) - (lb - j)
}
