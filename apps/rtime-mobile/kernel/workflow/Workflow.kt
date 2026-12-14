// SPDX-License-Identifier: AGPL-3.0-only
//
// core/workflow：Workflow Orchestrator 的客户端合同。对应设计文档第五章。
//
// 这一层是 owner「点一下就多一个能力」里 **T2 那一档**的载体：
// 工作流模板可以从服务端签名下发、可以热更新，因为它**只编排已注册的 capability，
// 不新增 capability**。一个模板做不到的事，模板改一百遍也做不到——
// 这正是它敢热更新的原因。
//
// 与之对应的硬约束（设计 5.1 与 5.3）：
//   - 不执行任意表达式。字段映射用下面这个受限引用语法，解析后就是数据，没有求值。
//   - 模板要带自己的 capability 白名单；**白名单变大 = 权限变大 = 必须重新经 owner**。
//   - 步骤数、扇出、重试、运行时长有上限；不允许无界。
package rtime.mobile.kernel

/** 步骤类型。拆开是为了让「plan 和 apply 之间必须有审批」变成可静态检查的事。 */
enum class StepKind { QUERY, ACTION_PLAN, AWAIT_APPROVAL, ACTION_APPLY }

/**
 * 受限引用。**这是「不执行任意代码」在编排层的落法。**
 *
 * 只认三种形状：
 *   - `$.event.<路径>`      触发事件的字段
 *   - `$.<步骤 id>.<路径>`   前序步骤的输出字段
 *   - 其它一律当**字面量字符串**，不做任何解释
 *
 * 没有函数调用、没有算术、没有条件表达式求值。想要更复杂的映射，
 * 就得在某个模块里实现成一个 query capability，然后过一次 review——这是特性不是限制。
 */
sealed class Ref {
    data class FromEvent(val path: String) : Ref()
    data class FromStep(val stepId: String, val path: String) : Ref()
    data class Literal(val value: String) : Ref()

    companion object {
        private val PATH = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")

        fun parse(raw: String): Ref {
            if (!raw.startsWith("$.")) return Literal(raw)
            val rest = raw.removePrefix("$.")
            val head = rest.substringBefore('.')
            val tail = rest.substringAfter('.', "")
            require(tail.isEmpty() || PATH.matches(tail)) {
                "引用路径含不允许的字符（只允许标识符和点）: $raw"
            }
            return if (head == "event") FromEvent(tail) else FromStep(head, tail)
        }
    }
}

/**
 * 步骤条件。同样不求值：只支持「某个引用存在 / 等于某字面量 / 不等于某字面量」。
 * 需要更复杂判断的，去写一个 query capability。
 */
sealed class Condition {
    object Always : Condition()
    data class Present(val ref: Ref) : Condition()
    data class Equals(val ref: Ref, val literal: String) : Condition()
    data class NotEquals(val ref: Ref, val literal: String) : Condition()
}

data class WorkflowStep(
    val id: String,
    val kind: StepKind,
    /** AWAIT_APPROVAL 步骤没有 capability，它等的是前一个 ACTION_PLAN。 */
    val capability: CapabilityKey?,
    val inputs: Map<String, Ref> = emptyMap(),
    val condition: Condition = Condition.Always,
    /** AWAIT_APPROVAL / ACTION_APPLY 指向自己对应的 ACTION_PLAN 步骤。 */
    val planStepId: String? = null,
    val maxRetries: Int = 0,
)

/** 编排预算。无界的编排等于把「事件总线」重新做成一团泥。 */
data class WorkflowLimits(
    val maxSteps: Int = 16,
    val maxFanOut: Int = 4,
    val maxRetriesPerStep: Int = 3,
    val maxRuntimeSeconds: Int = 900,
)

sealed class WorkflowViolation(val why: String) {
    class NotInAllowlist(val step: String, val key: CapabilityKey) :
        WorkflowViolation("步骤 $step 调用 $key，不在模板自己的 capability 白名单内")

    class NotRegistered(val step: String, val key: CapabilityKey) :
        WorkflowViolation("步骤 $step 调用 $key，当前装配里没有模块提供它")

    class KindMismatch(val step: String, val key: CapabilityKey, val expected: CapabilityKey.Kind) :
        WorkflowViolation("步骤 $step 是 ${expected.token} 类步骤，却引用了 ${key.kind.token} 类 $key")

    class UnknownStepRef(val step: String, val target: String) :
        WorkflowViolation("步骤 $step 引用了不存在的步骤 $target")

    class ApplyWithoutApproval(val step: String) :
        WorkflowViolation("步骤 $step 直接 apply，没有对应的 AWAIT_APPROVAL——两段式安全模型不允许")

    class Cycle(val chain: List<String>) :
        WorkflowViolation("步骤依赖成环: ${chain.joinToString(" -> ")}")

    class LimitExceeded(val what: String, val actual: Int, val limit: Int) :
        WorkflowViolation("$what = $actual，超过上限 $limit")

    class DuplicateStepId(val id: String) :
        WorkflowViolation("步骤 id 重复: $id")

    class ScopeExpanded(val added: Set<String>) :
        WorkflowViolation("新版模板扩大了 capability 白名单，新增 $added；" +
            "工作流更新不得静默扩大权限或数据范围，必须重新经 owner 批准")
}

/**
 * 一个工作流模板。
 *
 * @param capabilityAllowlist 模板自己声明能调用哪些 capability。它比装配里实际存在的
 *        capability 集合更窄——**模板不能因为客户端碰巧有某个能力就去用它**。
 * @param signature 下发签名占位。当前 spike 只保留字段和「未签名不装载」这条规则；
 *        真正的签名算法与密钥归属尚未定稿。
 */
data class WorkflowTemplate(
    val id: String,
    val version: Int,
    val triggerEvent: CapabilityKey,
    val steps: List<WorkflowStep>,
    val capabilityAllowlist: Set<CapabilityKey>,
    val limits: WorkflowLimits = WorkflowLimits(),
    val signature: String? = null,
) {
    init {
        require(triggerEvent.kind == CapabilityKey.Kind.EVENT) {
            "触发器必须是 event 类: $triggerEvent"
        }
        require("*" !in triggerEvent.raw) { "触发器不允许通配" }
    }

    /**
     * 静态校验。
     *
     * @param assembly 当前装配（决定 capability 是否真实存在）
     * @param previous 上一版同 id 模板；给了就检查「有没有静默扩大范围」
     */
    fun validate(assembly: Assembly, previous: WorkflowTemplate? = null): List<WorkflowViolation> {
        val out = mutableListOf<WorkflowViolation>()

        if (steps.size > limits.maxSteps) {
            out += WorkflowViolation.LimitExceeded("步骤数", steps.size, limits.maxSteps)
        }

        val seen = mutableSetOf<String>()
        for (s in steps) if (!seen.add(s.id)) out += WorkflowViolation.DuplicateStepId(s.id)

        val byId = steps.associateBy { it.id }
        val registered = assembly.providers.keys

        for (s in steps) {
            if (s.maxRetries > limits.maxRetriesPerStep) {
                out += WorkflowViolation.LimitExceeded(
                    "步骤 ${s.id} 重试数", s.maxRetries, limits.maxRetriesPerStep)
            }

            s.capability?.let { key ->
                if (key !in capabilityAllowlist) out += WorkflowViolation.NotInAllowlist(s.id, key)
                if (key !in registered) out += WorkflowViolation.NotRegistered(s.id, key)
                val expected = when (s.kind) {
                    StepKind.QUERY -> CapabilityKey.Kind.QUERY
                    StepKind.ACTION_PLAN, StepKind.ACTION_APPLY -> CapabilityKey.Kind.ACTION
                    StepKind.AWAIT_APPROVAL -> null
                }
                if (expected != null && key.kind != expected) {
                    out += WorkflowViolation.KindMismatch(s.id, key, expected)
                }
            }

            // 引用的前序步骤必须存在
            for (ref in s.inputs.values) {
                if (ref is Ref.FromStep && ref.stepId !in byId) {
                    out += WorkflowViolation.UnknownStepRef(s.id, ref.stepId)
                }
            }
            when (val c = s.condition) {
                is Condition.Present -> checkRef(s.id, c.ref, byId, out)
                is Condition.Equals -> checkRef(s.id, c.ref, byId, out)
                is Condition.NotEquals -> checkRef(s.id, c.ref, byId, out)
                Condition.Always -> Unit
            }
            s.planStepId?.let { if (it !in byId) out += WorkflowViolation.UnknownStepRef(s.id, it) }

            // 两段式安全模型：apply 之前必须有针对同一 plan 的 AWAIT_APPROVAL
            if (s.kind == StepKind.ACTION_APPLY) {
                val plan = s.planStepId
                val approved = plan != null && steps.any {
                    it.kind == StepKind.AWAIT_APPROVAL && it.planStepId == plan
                }
                if (!approved) out += WorkflowViolation.ApplyWithoutApproval(s.id)
            }
        }

        detectCycles(out)

        // 扇出：同一个前序步骤被多少个后续直接依赖
        val fanOut = mutableMapOf<String, Int>()
        for (s in steps) {
            for (dep in dependenciesOf(s)) fanOut[dep] = (fanOut[dep] ?: 0) + 1
        }
        fanOut.filterValues { it > limits.maxFanOut }.forEach { (step, n) ->
            out += WorkflowViolation.LimitExceeded("步骤 $step 的扇出", n, limits.maxFanOut)
        }

        // 范围不得静默扩大
        previous?.let { prev ->
            val added = (capabilityAllowlist - prev.capabilityAllowlist).map { it.raw }.toSet()
            if (added.isNotEmpty()) out += WorkflowViolation.ScopeExpanded(added)
        }
        return out
    }

    private fun checkRef(
        stepId: String, ref: Ref, byId: Map<String, WorkflowStep>,
        out: MutableList<WorkflowViolation>,
    ) {
        if (ref is Ref.FromStep && ref.stepId !in byId) {
            out += WorkflowViolation.UnknownStepRef(stepId, ref.stepId)
        }
    }

    private fun dependenciesOf(s: WorkflowStep): Set<String> {
        val deps = mutableSetOf<String>()
        for (r in s.inputs.values) if (r is Ref.FromStep) deps += r.stepId
        when (val c = s.condition) {
            is Condition.Present -> (c.ref as? Ref.FromStep)?.let { deps += it.stepId }
            is Condition.Equals -> (c.ref as? Ref.FromStep)?.let { deps += it.stepId }
            is Condition.NotEquals -> (c.ref as? Ref.FromStep)?.let { deps += it.stepId }
            Condition.Always -> Unit
        }
        s.planStepId?.let { deps += it }
        return deps - s.id
    }

    private fun detectCycles(out: MutableList<WorkflowViolation>) {
        val byId = steps.associateBy { it.id }
        val state = mutableMapOf<String, Int>()
        val stack = mutableListOf<String>()
        var reported = false

        fun dfs(node: String) {
            if (reported) return
            state[node] = 1
            stack += node
            for (next in dependenciesOf(byId[node] ?: return).filter { it in byId }) {
                when (state[next] ?: 0) {
                    1 -> { out += WorkflowViolation.Cycle(stack.dropWhile { it != next } + next); reported = true; return }
                    0 -> dfs(next)
                }
            }
            state[node] = 2
            stack.removeAt(stack.size - 1)
        }
        for (s in steps) if ((state[s.id] ?: 0) == 0) dfs(s.id)
    }
}
