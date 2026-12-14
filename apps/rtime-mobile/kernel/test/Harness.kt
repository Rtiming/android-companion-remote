// SPDX-License-Identifier: AGPL-3.0-only
//
// 测试夹具。故意最小：这一层没有 Gradle，也就没有 JUnit
// （见 tools/build.sh 顶部的理由）。断言靠 require/抛异常，跑法靠一个 main。
//
// **模块的自测由模块自己提供**：每个有实现的模块在 `test/ModuleTests.kt` 里写一个
// `fun moduleTests()`，运行器按 module.json 发现的 id 反射调用它。
// 于是新增一块积木**不用改运行器**——这是「新增模块只增不改」在测试层的落法。
package rtime.mobile.kernel

object T {
    var failures = 0

    fun section(name: String) {
        println("== $name ==")
    }

    fun check(name: String, body: () -> Unit) {
        try {
            body()
            println("  ok  $name")
        } catch (e: Throwable) {
            failures++
            println("FAIL  $name: ${e.message}")
        }
    }

    /** 期望抛出特定异常。**什么都没抛**也算失败——护栏不响就是护栏坏了。 */
    inline fun <reified E : Throwable> expect(name: String, crossinline body: () -> Unit) {
        try {
            body()
        } catch (e: Throwable) {
            if (e is E) { println("  ok  $name"); return }
            failures++
            println("FAIL  $name: 期望 ${E::class.simpleName}，实际 ${e::class.simpleName}: ${e.message}")
            return
        }
        failures++
        println("FAIL  $name: 期望抛 ${E::class.simpleName}，但什么都没抛")
    }
}
