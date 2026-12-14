// SPDX-License-Identifier: AGPL-3.0-only
//
// core/protocol 的 Card 合同：**server-driven UI 的边界就在这个文件里**。
// 对应设计文档第 3.4 节，以及分档文档 T1。
//
// 为什么它值得单独一个文件：owner 要「模块中心点一下就多一个界面，不用重装 APK」。
// 能做到的部分**全部**由这里的白名单决定——
//   - 服务端能下发的是**已内置组件的重新排列**（T1，热加）；
//   - 服务端下发一个客户端没有的组件类型 = 被拒（要新组件就得发版，T4）。
// 换句话说：**新增布局可以热加，新增组件不行。**这不是保守，是「不下载任意代码」
// 这条红线在 UI 层唯一诚实的落法。
package rtime.mobile.kernel

/**
 * 客户端内置的组件词汇表。服务端只能从这里挑，不能发明。
 *
 * 加一个枚举值 = 改客户端代码 = 发版（T4）。这一点必须刺眼，所以词汇表故意放在
 * 内核里而不是某个模块里：谁想加组件，谁就要改内核并过 review。
 */
enum class CardComponent(val token: String) {
    TITLE("title"),
    TEXT("text"),
    KEY_VALUE("key_value"),
    METRIC("metric"),
    STATUS_BADGE("status_badge"),
    /** 来源与新鲜度。**任何展示事实的卡片都必须带它**，见 CardSpec.validate。 */
    SOURCE_FOOTNOTE("source_footnote"),
    TIMESTAMP("timestamp"),
    PROGRESS("progress"),
    DIVIDER("divider"),
    /** 只能引用一个已注册的 action capability，不能内联任何可执行内容。 */
    ACTION_REF("action_ref"),
    /** 未知类型的安全降级位；客户端遇到不认识的卡片时用它，而不是尝试执行。 */
    FALLBACK_SUMMARY("fallback_summary");

    companion object {
        fun from(token: String): CardComponent? = entries.firstOrNull { it.token == token }
    }
}

/** 一个卡片槽位：组件类型 + 纯数据。**没有 script、没有 url handler、没有 html。** */
data class CardSlot(
    val component: CardComponent,
    /** 纯文本/数字字段。值一律当数据，不做任何求值。 */
    val fields: Map<String, String> = emptyMap(),
    /** 仅 ACTION_REF 使用：指向一个已注册的 action capability。 */
    val actionRef: CapabilityKey? = null,
) {
    init {
        require(component == CardComponent.ACTION_REF || actionRef == null) {
            "只有 ACTION_REF 槽位可以带 actionRef，收到 $component"
        }
        require(component != CardComponent.ACTION_REF || actionRef != null) {
            "ACTION_REF 槽位必须给出 actionRef"
        }
        actionRef?.let {
            require(it.kind == CapabilityKey.Kind.ACTION) { "actionRef 必须是 action 类: $it" }
        }
    }
}

/** 服务端下发卡片被拒的原因。每一条都对应一次「本可以变成远程代码执行」的机会。 */
sealed class CardRejection(val why: String) {
    class UnknownCardType(val type: String) :
        CardRejection("卡片类型 $type 不在客户端白名单内——新增卡片类型需要发版")

    class UnknownComponent(val token: String) :
        CardRejection("组件 $token 不在客户端词汇表内——新增组件需要发版")

    class ExecutableContent(val field: String) :
        CardRejection("字段 $field 含疑似可执行内容（script/javascript:/data: 等），一律拒绝")

    class UnregisteredAction(val key: CapabilityKey) :
        CardRejection("卡片引用了未注册的 action $key")

    class MissingProvenance(val type: String) :
        CardRejection("卡片 $type 展示事实但没有 SOURCE_FOOTNOTE——来源与新鲜度不是可选项")

    class TooManySlots(val count: Int, val limit: Int) :
        CardRejection("卡片有 $count 个槽位，上限 $limit")
}

/**
 * 服务端下发的卡片规格。
 *
 * `type` 也在白名单内：客户端知道每种 type 该怎么渲染。服务端能自由决定的只有
 * **槽位的组合与内容**——这就是 T1 那一档能热加的全部范围。
 */
data class CardSpec(
    val type: String,
    val slots: List<CardSlot>,
    /** 卡片模板版本；旧客户端遇到不认识的版本要降级，不是崩溃。 */
    val templateVersion: Int = 1,
) {
    companion object {
        /** 客户端内置的卡片类型白名单。加一项 = 发版。 */
        val ALLOWED_TYPES = setOf(
            "timeline_item.v1",
            "schedule_card.v1",
            "approval_preview.v1",
            "sync_gap_warning.v1",
            "module_catalog_entry.v1",
            "generic_summary.v1",
        )

        /** 展示事实的卡片必须带来源脚注；纯操作/降级卡片除外。 */
        val PROVENANCE_EXEMPT = setOf("approval_preview.v1", "generic_summary.v1")

        const val MAX_SLOTS = 24

        /**
         * 可执行内容的启发式拒绝表。
         *
         * 说清楚这条的地位：它是**第二道**门，不是第一道。第一道是「组件词汇表里根本没有
         * 能执行内容的组件」——没有 WebView 槽位、没有 html 槽位、没有 url handler 槽位。
         * 这张表挡的是「有人后来加了个能渲染富文本的组件」这类回归，
         * 属于纵深防御，**不能拿它当唯一依据**。
         */
        private val EXECUTABLE_MARKERS = listOf(
            "<script", "javascript:", "data:text/html", "vbscript:",
            "onerror=", "onload=", "onclick=", "srcdoc=",
        )
    }

    /**
     * 校验一张下发卡片。
     *
     * @param registeredActions 当前装配里真实注册的 action capability。
     *        卡片引用一个没装配的动作要被拒——否则「服务端下发一张卡片」就能变成
     *        「服务端探测客户端有什么能力」。
     */
    fun validate(registeredActions: Set<CapabilityKey>): List<CardRejection> {
        val out = mutableListOf<CardRejection>()
        if (type !in ALLOWED_TYPES) out += CardRejection.UnknownCardType(type)
        if (slots.size > MAX_SLOTS) out += CardRejection.TooManySlots(slots.size, MAX_SLOTS)

        for (slot in slots) {
            for ((k, v) in slot.fields) {
                val lowered = v.lowercase()
                if (EXECUTABLE_MARKERS.any { it in lowered }) {
                    out += CardRejection.ExecutableContent(k)
                }
            }
            slot.actionRef?.let {
                if (it !in registeredActions) out += CardRejection.UnregisteredAction(it)
            }
        }

        val needsProvenance = type in ALLOWED_TYPES && type !in PROVENANCE_EXEMPT
        if (needsProvenance && slots.none { it.component == CardComponent.SOURCE_FOOTNOTE }) {
            out += CardRejection.MissingProvenance(type)
        }
        return out
    }

    /** 未知卡片的安全降级：显示摘要，**不尝试渲染、不尝试执行**。 */
    fun degradeToFallback(reason: String): CardSpec = CardSpec(
        type = "generic_summary.v1",
        slots = listOf(
            CardSlot(CardComponent.FALLBACK_SUMMARY, mapOf(
                "original_type" to type,
                "reason" to reason,
            )),
        ),
        templateVersion = 1,
    )
}
