package net.azisaba.automaticbackupscript.util

import java.time.Duration
import java.time.Instant

fun Duration.toCompactString(): String {
    val total = seconds
    if (total < 60) return "${total}秒"
    val days = total / 86_400
    val hours = (total % 86_400) / 3_600
    val minutes = (total % 3_600) / 60
    return buildString {
        if (days > 0) append("${days}日")
        if (hours > 0) append("${hours}時間")
        if (days == 0L && minutes > 0) append("${minutes}分")
    }.ifEmpty { "${total}秒" }
}

fun formatAge(age: Duration?): String {
    if (age == null) return "不明"
    return if (age.isNegative) "0秒前" else age.toCompactString() + "前"
}

fun formatTimestamp(instant: Instant?): String {
    if (instant == null) return "不明"
    return instant.toString()
}
