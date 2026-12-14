// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.remote_ui

object KeypadPolicy {
    private val pin = Regex("[0-9]{4,16}")
    private val digitId = Regex("(?:key|digit|num|pin_key)_?([0-9])")
    private val enterId = Regex("(?:key_?(?:enter|ok|confirm)|(?:ok|confirm|enter)_?(?:button|btn|key)|miui_keyguard_pin_ok)")
    private val digitLabel = Regex("[0-9]")
    fun validPin(value: String) = pin.matches(value)

    data class Key(val index: Int, val id: String, val text: String, val description: String, val bounds: List<Int>)
    data class Pad(val digits: Map<Char, Int>, val enter: Int?)

    private fun containsBounds(outer: List<Int>, inner: List<Int>): Boolean =
        outer.size == 4 && inner.size == 4 &&
            outer[0] <= inner[0] && outer[1] <= inner[1] &&
            outer[2] >= inner[2] && outer[3] >= inner[3]

    /** 合并同一物理按键外层容器与内层数字 TextView 的嵌套边界；两个互不包含的候选仍按歧义拒绝。 */
    private fun collapseNested(keys: List<Key>): List<Key> {
        val unique = keys.distinctBy { it.bounds }
        if (unique.size <= 1) return unique
        val enclosing = unique.filter { outer -> unique.all { inner -> containsBounds(outer.bounds, inner.bounds) } }
        return if (enclosing.size == 1) enclosing else unique
    }

    /** The caller scopes candidates to a single SystemUI container and validates their bounds. */
    fun resolve(keys: List<Key>, required: Set<Char>, namedContainer: Boolean): Pad? {
        fun id(key: Key) = key.id.substringAfterLast('/')
        fun labeled(key: Key): Char? {
            val labels = listOf(key.text, key.description).filter(digitLabel::matches).distinct()
            return labels.singleOrNull()?.single()
        }
        val byId = keys.mapNotNull { key ->
            digitId.matchEntire(id(key))?.groupValues?.get(1)?.single()?.let { it to key }
        }.groupBy({ it.first }, { it.second })
        val byLabel = keys.mapNotNull { key -> labeled(key)?.let { it to key } }
            .groupBy({ it.first }, { it.second })
        val selected = ('0'..'9').mapNotNull { digit ->
            // Accessibility can expose the same physical key through multiple nested nodes.
            val keysForDigit = collapseNested((byId[digit] ?: byLabel[digit]).orEmpty())
            keysForDigit.singleOrNull()?.let { digit to it }
        }.toMap()
        // Numeric text alone is insufficient to identify a keypad outside a named PIN container.
        if (!selected.keys.containsAll(required) || (!namedContainer && selected.size != 10)) return null
        if (selected.values.map { it.bounds }.toSet().size != selected.size) return null
        val enter = collapseNested(
            keys.filter { enterId.matches(id(it)) }.ifEmpty {
                keys.filter { it.text in enterLabels || it.description in enterLabels }
            }
        ).singleOrNull()?.index
        return Pad(selected.mapValues { it.value.index }, enter)
    }

    private val enterLabels = setOf("确定", "确认", "完成", "输入", "OK", "Ok", "ok", "Confirm", "Done", "Enter", "Submit")
}
