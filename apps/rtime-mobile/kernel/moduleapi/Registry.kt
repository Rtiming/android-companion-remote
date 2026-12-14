// SPDX-License-Identifier: AGPL-3.0-only
//
// core/module-api：Capability Registry。对应设计文档 4.2–4.3 节。
//
// 模块不按实现类互相寻找，而按 capability key 请求能力。
// 装配时做的这几项校验是这套架构**唯一真正防住「模块间偷偷耦合」的地方**——
// 校验松了，架构图就只是一张图。
package rtime.mobile.kernel

/** 装配结果：哪些模块启动了、哪些降级了、每个 capability 由谁提供。 */
data class Assembly(
    val shell: String,
    val started: List<String>,
    val degraded: Map<String, List<CapabilityKey>>,
    val providers: Map<CapabilityKey, String>,
) {
    /** 本次装配里真实可用的 action capability。Card 校验要用它，见 CardSpec.validate。 */
    val registeredActions: Set<CapabilityKey>
        get() = providers.keys.filter { it.kind == CapabilityKey.Kind.ACTION }.toSet()
}

/**
 * 一个装配壳（composition root）。
 *
 * 两个壳的取模块方式**故意不同**，这是安全模型不是省事：
 *  - `app-internal` 收下 `modules/` 里所有 internal 允许的模块 —— 加模块零登记；
 *  - `app-store` 只收显式白名单里的模块，且模块自己也要 store=allowed ——
 *    **两道独立的门**，漏一道不生效。新增模块默认进不了公开包，这是对的。
 */
data class Shell(
    val name: String,
    /** null = 自动收录（internal lane）；非 null = 显式白名单（store lane）。 */
    val explicitAllowlist: Set<String>?,
) {
    companion object {
        fun internal() = Shell("app-internal", null)
        fun store(allowlist: Set<String>) = Shell("app-store", allowlist)
        fun adminBridge() = Shell("app-admin-bridge", null)
    }
}

class CapabilityRegistry(private val modules: List<ModuleManifest>) {

    /** 兼容旧调用点：按壳名装配，internal 自动收录、store 走空白名单。 */
    fun assemble(shellName: String): Assembly = assemble(
        if (shellName == "app-store") Shell.store(emptySet()) else Shell(shellName, null)
    )

    fun assemble(shell: Shell): Assembly {
        require(shell.name in setOf("app-internal", "app-store", "app-admin-bridge"))
        val forStore = shell.name == "app-store"
        val forAdmin = shell.name == "app-admin-bridge"

        // ⓪ manifest 自检。放在最前：manifest 本身不自洽时，后面的校验全无意义。
        val selfErrors = modules.flatMap { it.selfCheck() }
        if (selfErrors.isNotEmpty()) throw KernelError.ManifestInvalid(selfErrors)

        // ① 白名单门（只对 store lane）：不在名单里的模块**物理上**不进依赖图
        val inShell = modules.filter {
            shell.explicitAllowlist?.contains(it.id) ?: if (forAdmin)
                (it.distributionAdmin == Distribution.ALLOWED) else (it.distributionInternal == Distribution.ALLOWED)
        }
        shell.explicitAllowlist?.forEach { id ->
            require(modules.any { it.id == id }) { "${shell.name} 白名单引用了不存在的模块: $id" }
        }

        // ② 分发门：模块自己的分发档位。与白名单是**两道独立的门**
        for (m in inShell) {
            val d = if (forStore) m.distributionStore else if (forAdmin) m.distributionAdmin else m.distributionInternal
            if (d != Distribution.ALLOWED) throw KernelError.NotDistributable(m.id, shell.name)
        }

        // ③ 通配订阅
        for (m in inShell) {
            if (m.subscribes.any { "*" in it.raw }) throw KernelError.WildcardSubscription(m.id)
        }

        // ④ 提供者唯一性（或有明确优先级）
        val providers = mutableMapOf<CapabilityKey, ModuleManifest>()
        for (m in inShell) {
            for (key in m.provides) {
                val prev = providers[key]
                if (prev == null) { providers[key] = m; continue }
                val a = prev.priority
                val b = m.priority
                if (a == null || b == null || a == b) {
                    throw KernelError.DuplicateProvider(key, prev.id, m.id)
                }
                if (b > a) providers[key] = m
            }
        }

        // ⑤ 版本相容 + ⑥ required 缺失时按 manifest 声明的行为处理
        val degraded = mutableMapOf<String, MutableList<CapabilityKey>>()
        val started = mutableListOf<String>()
        for (m in inShell) {
            var missing = false
            for (need in m.requires) {
                val p = providers.keys.firstOrNull {
                    it.raw.substringBeforeLast(".v") == need.raw.substringBeforeLast(".v")
                }
                if (p == null) {
                    if (m.onMissingRequirement == OnMissingRequirement.REFUSE_START) {
                        throw KernelError.MissingRequirement(m.id, need)
                    }
                    degraded.getOrPut(m.id) { mutableListOf() } += need
                    missing = true
                } else if (p.major != need.major) {
                    throw KernelError.VersionMismatch(m.id, need, p.major)
                }
            }
            if (!missing || m.onMissingRequirement == OnMissingRequirement.DEGRADE) started += m.id
        }

        // ⑦ 循环依赖
        detectCycles(inShell, providers)

        return Assembly(
            shell.name, started, degraded.mapValues { it.value.toList() },
            providers.mapValues { it.value.id },
        )
    }

    private fun detectCycles(inShell: List<ModuleManifest>, providers: Map<CapabilityKey, ModuleManifest>) {
        val edges = inShell.associate { m ->
            m.id to m.requires.mapNotNull { providers[it]?.id }.filter { it != m.id }.toSet()
        }
        val state = mutableMapOf<String, Int>()   // 0 未访问 1 在栈上 2 已完成
        val stack = mutableListOf<String>()

        fun dfs(node: String) {
            state[node] = 1
            stack += node
            for (next in edges[node].orEmpty()) {
                when (state[next] ?: 0) {
                    1 -> throw KernelError.DependencyCycle(stack.dropWhile { it != next } + next)
                    0 -> dfs(next)
                }
            }
            state[node] = 2
            stack.removeAt(stack.size - 1)
        }
        for (m in inShell) if ((state[m.id] ?: 0) == 0) dfs(m.id)
    }
}
