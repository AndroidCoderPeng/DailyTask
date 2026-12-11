package com.pengxh.daily.app.mqtt

/**
 * 重放窗口：n 大于 lastN 直接接受；窗口内允许小幅乱序（未见过即可）；超出窗口拒绝。
 */
class ReplayWindow(private val window: Int = 64) {
    private var lastN = -1L
    private val seen = HashSet<Long>()

    fun accept(n: Long): Boolean {
        if (n <= lastN - window) return false
        if (n > lastN) {
            lastN = n
            seen.add(n)
        } else {
            if (!seen.add(n)) return false
        }
        seen.removeAll { it <= lastN - window }
        return true
    }
}