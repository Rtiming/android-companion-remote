// SPDX-License-Identifier: AGPL-3.0-only
//
// core/protocol 的 spike 实现：Query / Action / Event 信封与 Action 状态机。
// 对应设计文档第 3.1–3.3 节。**spike，非冻结 schema。**
package rtime.mobile.kernel

/** Query：无副作用读取。必须显式携带新鲜度与来源，不允许偷偷产生写动作。 */
data class QueryResult<T>(
    val data: T?,
    val source: String,
    val freshnessSeconds: Long?,
    val status: Status,
) {
    enum class Status { OK, PARTIAL, STALE, UNAVAILABLE }
}

/**
 * Action 状态机（设计 3.2 节，逐字对应）：
 *
 *   requested -> planned -> previewed -> awaiting_owner_approval
 *             -> approved -> applying -> applied -> verified -> receipted
 *                       \-> rejected / expired / failed / compensated
 *
 * 这个状态机是「两阶段安全模型」的骨架：模型只能请求 plan，**不能跳过 approval 直接 apply**。
 */
enum class ActionState {
    REQUESTED, PLANNED, PREVIEWED, AWAITING_OWNER_APPROVAL,
    APPROVED, APPLYING, APPLIED, VERIFIED, RECEIPTED,
    REJECTED, EXPIRED, FAILED, COMPENSATED;

    val terminal: Boolean
        get() = this in setOf(RECEIPTED, REJECTED, EXPIRED, FAILED, COMPENSATED)
}

/** 风险等级决定是否强制逐次确认。高风险动作**不接受**批量授权。 */
enum class RiskLevel { NONE, LOW, MEDIUM, HIGH }

private val ALLOWED: Map<ActionState, Set<ActionState>> = mapOf(
    ActionState.REQUESTED to setOf(ActionState.PLANNED, ActionState.FAILED, ActionState.EXPIRED),
    ActionState.PLANNED to setOf(ActionState.PREVIEWED, ActionState.FAILED, ActionState.EXPIRED),
    ActionState.PREVIEWED to setOf(
        ActionState.AWAITING_OWNER_APPROVAL, ActionState.APPROVED,
        ActionState.REJECTED, ActionState.EXPIRED,
    ),
    ActionState.AWAITING_OWNER_APPROVAL to setOf(
        ActionState.APPROVED, ActionState.REJECTED, ActionState.EXPIRED,
    ),
    ActionState.APPROVED to setOf(ActionState.APPLYING, ActionState.EXPIRED),
    ActionState.APPLYING to setOf(ActionState.APPLIED, ActionState.FAILED, ActionState.COMPENSATED),
    ActionState.APPLIED to setOf(ActionState.VERIFIED, ActionState.FAILED, ActionState.COMPENSATED),
    ActionState.VERIFIED to setOf(ActionState.RECEIPTED),
)

/**
 * 一次动作的生命周期。
 *
 * @param riskLevel 高风险时**必须**经 AWAITING_OWNER_APPROVAL，不允许 PREVIEWED 直接 APPROVED。
 * @param idempotencyKey 幂等键。重放同一个键不产生第二次外部写。
 */
class ActionPlan(
    val capability: CapabilityKey,
    val riskLevel: RiskLevel,
    val idempotencyKey: String,
    val ownerApprovalRequired: Boolean = riskLevel >= RiskLevel.HIGH,
) {
    var state: ActionState = ActionState.REQUESTED
        private set

    private val _history = mutableListOf(ActionState.REQUESTED)
    val history: List<ActionState> get() = _history.toList()

    init {
        require(capability.kind == CapabilityKey.Kind.ACTION) {
            "ActionPlan 只能承载 action 类 capability，收到 ${capability.kind}"
        }
    }

    fun transitionTo(next: ActionState) {
        check(!state.terminal) { "$state 是终态，不能再转到 $next" }
        val ok = ALLOWED[state].orEmpty()
        check(next in ok) { "非法状态转移: $state -> $next（允许 $ok）" }
        // 这条是安全门，不是形式检查：高风险动作绕过 owner 审批就是这套模型存在的理由
        if (next == ActionState.APPROVED && ownerApprovalRequired &&
            state != ActionState.AWAITING_OWNER_APPROVAL
        ) {
            error("高风险动作必须先进入 AWAITING_OWNER_APPROVAL，不能从 $state 直接 APPROVED")
        }
        state = next
        _history += next
    }
}

/** Event：已发生的事实，不是命令。跨网络用 CloudEvents 1.0 语义。 */
data class Event(
    val type: CapabilityKey,
    val id: String,
    val source: String,
    val subject: String? = null,
    val time: String,
    val sensitivity: String? = null,
    /** 敏感正文不进 event——传 ResourceRef，消费者再按 scope 读取。 */
    val dataRef: ResourceRef? = null,
) {
    init {
        require(type.kind == CapabilityKey.Kind.EVENT) { "Event.type 必须是 event 类: $type" }
    }
}
