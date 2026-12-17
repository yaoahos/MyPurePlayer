package com.yaoahos.mypureplayer.ui.components

import androidx.compose.ui.text.style.LineBreak

/**
 * 全站统一的换行规则（2026-12-16 用户定调：「像聊天框那样换行」）。
 *
 * **规则**：每一行都填满，能在哪断就在哪断，只要求标点不落在行首。
 *
 * ## 为什么 ICU 自己做不到「填满」
 *
 * 用户实测：`居家男人.The.Family.Man.2000...` 折行后第一行只有「居家男」，
 * 第二行才从「人」开始 —— 第一行几乎全空。
 *
 * 这不是列宽问题，而是 Unicode 断行规则 UAX #14 的 **LB29（IS × AL）**：
 * 句点属于 IS（Infix Numeric Separator），它与其后紧跟的字母之间**禁止断开**。
 * 再叠加 LB13（标点之前禁止断开），`人.The.Family.Man.2000.UHD.BluRay` 这一整串
 * 在 ICU 眼里就是一个不可断的巨型单元；唯一能断的地方只剩汉字之间（CJK 规则），
 * 于是排版器把巨块整体推到第二行，第一行停在「男|人」—— 用户看到的就是半空行。
 *
 * （JDK 的 `java.text.BreakIterator` 在此处给出「每个句点后都可断」的结果，
 * 与 UAX #14 不一致，属 AWT 自身实现差异；Android 用 ICU，行为以标准为准。）
 *
 * ## 做法：每个字符后面放断点，唯独标点前不放
 *
 * 在**每个字符之后**插入 U+200B（ZERO WIDTH SPACE，零宽、不可见）。
 * 它属于 BA（Break After）类，插入后该位置必然允许断开，从而绕开 LB29 的粘滞；
 * 唯一的例外是「下一个字符是标点」时不插 —— 这样标点被牢牢粘在前一个字上，
 * 永远不会掉到行首（等价于人工实现 LB13）。
 *
 * 效果就是「聊天框式」：行尾一直填到最后一个放得下的字符，各行长度接近，
 * 既不会出现半空行，也不会把标点甩到行首。U+200B 零宽，不改变任何字形与间距。
 *
 * 前几轮的错误做法（已全部删除）：按段长阈值插断点、区分中英文标点、
 * 用 U+2060（WORD JOINER）把标点粘住 —— 最后那个恰好强化了 LB29 的粘滞，
 * 让整串更不可断，是「中文三四个字就换行」的直接推手。
 */
private const val ZWSP = "\u200B"

/** 不允许出现在行首的标点：中文句读 + 英文闭合/后置标点 */
private const val NO_LINE_START =
    "。，、；：？！）】》」』”’…·" + ",.;:?!)]}%"

/**
 * 换行策略：`Simple`。
 *
 * 不做短语级收拢（`Paragraph` 会把整短语前移，制造更明显的行尾空白）。
 */
val WrapLineBreak: LineBreak = LineBreak.Simple

/**
 * 为文本建立「处处可断、标点除外」的断点。
 *
 * 短文本（< 8 字符）不可能折行，直接返回，避免无谓分配与字符串拼接开销。
 */
fun wrapText(text: String): String {
    if (text.length < 8) return text
    // 每个字符后都可能插一个 ZWSP，最坏是两倍长度
    val sb = StringBuilder(text.length * 2)
    for (i in text.indices) {
        val ch = text[i]
        sb.append(ch)
        val next = text.getOrNull(i + 1) ?: break
        // 空白本身可断，不必再插
        if (next.isWhitespace()) continue
        // 下一个是标点：不插，让标点粘住前一个字，杜绝行首标点
        if (next in NO_LINE_START) continue
        sb.append(ZWSP)
    }
    return sb.toString()
}
