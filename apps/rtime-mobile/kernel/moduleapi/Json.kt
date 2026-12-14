// SPDX-License-Identifier: AGPL-3.0-only
//
// 一个**故意最小**的 JSON 读取器。
//
// 为什么手写而不是拉依赖：这一层是纯 Kotlin/JVM，用 kotlinc 直接编译，没有 Gradle
// （见 tools/build.sh 顶部的理由）。为了读几个 manifest 拉 kotlinx.serialization
// 就要拉进整套 Gradle + 插件，代价不成比例。
//
// 它**不是**通用 JSON 库：不做流式、不容忍注释、不追求错误信息友好。
// 它只需要能读 `module.json` 这一种形状，读错就抛异常。这是有意的——
// manifest 读不动应该在装配时炸，不应该被宽容地跳过。
package rtime.mobile.kernel

sealed class Json {
    data class Str(val value: String) : Json()
    data class Num(val value: Double) : Json()
    data class Bool(val value: Boolean) : Json()
    object Null : Json()
    data class Arr(val items: List<Json>) : Json()
    data class Obj(val entries: Map<String, Json>) : Json()

    // ── 取值助手。取不到就抛，不给默认值兜底 —— manifest 缺字段是缺陷不是常态 ──

    fun obj(): Map<String, Json> = (this as? Obj)?.entries
        ?: throw IllegalArgumentException("期望 object，实际 ${this::class.simpleName}")

    fun str(): String = (this as? Str)?.value
        ?: throw IllegalArgumentException("期望 string，实际 ${this::class.simpleName}")

    fun bool(): Boolean = (this as? Bool)?.value
        ?: throw IllegalArgumentException("期望 boolean，实际 ${this::class.simpleName}")

    fun int(): Int = (this as? Num)?.value?.toInt()
        ?: throw IllegalArgumentException("期望 number，实际 ${this::class.simpleName}")

    fun arr(): List<Json> = (this as? Arr)?.items
        ?: throw IllegalArgumentException("期望 array，实际 ${this::class.simpleName}")

    fun strList(): List<String> = arr().map { it.str() }

    operator fun get(key: String): Json? = (this as? Obj)?.entries?.get(key)

    fun required(key: String): Json = get(key)
        ?: throw IllegalArgumentException("manifest 缺必填字段: $key")

    companion object {
        fun parse(text: String): Json {
            val p = Parser(text)
            val v = p.value()
            p.skipWs()
            require(p.done) { "JSON 尾部有多余内容，位置 ${p.pos}" }
            return v
        }
    }

    private class Parser(private val s: String) {
        var pos = 0
        val done: Boolean get() = pos >= s.length

        fun skipWs() { while (pos < s.length && s[pos].isWhitespace()) pos++ }

        fun value(): Json {
            skipWs()
            require(pos < s.length) { "JSON 意外结束" }
            return when (s[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> Str(string())
                't' -> { expect("true"); Bool(true) }
                'f' -> { expect("false"); Bool(false) }
                'n' -> { expect("null"); Null }
                else -> num()
            }
        }

        private fun expect(lit: String) {
            require(s.startsWith(lit, pos)) { "位置 $pos 期望 $lit" }
            pos += lit.length
        }

        private fun obj(): Json {
            pos++ // {
            val out = LinkedHashMap<String, Json>()
            skipWs()
            if (pos < s.length && s[pos] == '}') { pos++; return Obj(out) }
            while (true) {
                skipWs()
                val k = string()
                skipWs()
                require(s[pos] == ':') { "位置 $pos 期望 ':'" }
                pos++
                val v = value()
                require(out.put(k, v) == null) { "重复键: $k" }
                skipWs()
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return Obj(out) }
                    else -> throw IllegalArgumentException("位置 $pos 期望 ',' 或 '}'")
                }
            }
        }

        private fun arr(): Json {
            pos++ // [
            val out = mutableListOf<Json>()
            skipWs()
            if (pos < s.length && s[pos] == ']') { pos++; return Arr(out) }
            while (true) {
                out += value()
                skipWs()
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return Arr(out) }
                    else -> throw IllegalArgumentException("位置 $pos 期望 ',' 或 ']'")
                }
            }
        }

        private fun string(): String {
            require(s[pos] == '"') { "位置 $pos 期望字符串" }
            pos++
            val sb = StringBuilder()
            while (s[pos] != '"') {
                if (s[pos] == '\\') {
                    pos++
                    when (val c = s[pos]) {
                        '"', '\\', '/' -> sb.append(c)
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            sb.append(s.substring(pos + 1, pos + 5).toInt(16).toChar())
                            pos += 4
                        }
                        else -> throw IllegalArgumentException("未知转义: \\$c")
                    }
                } else sb.append(s[pos])
                pos++
            }
            pos++
            return sb.toString()
        }

        private fun num(): Json {
            val start = pos
            while (pos < s.length && (s[pos].isDigit() || s[pos] in "-+.eE")) pos++
            return Num(s.substring(start, pos).toDouble())
        }
    }
}
