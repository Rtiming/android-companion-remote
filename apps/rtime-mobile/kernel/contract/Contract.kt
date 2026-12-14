// SPDX-License-Identifier: AGPL-3.0-only
//
// core/contract 的 spike 实现：稳定标识、ResourceRef、错误与版本规则。
// 对应 docs/architecture.md「模块内核」。
//
// **这是 spike，不是冻结 schema**。见同目录 ../README.md。
package rtime.mobile.kernel

/** Capability key，如 `recording.upload.action.v1`。形状是 `<域>.<名>.<类>.v<主版本>`。 */
data class CapabilityKey(val raw: String) {
    val kind: Kind
    val major: Int

    init {
        val parts = raw.split(".")
        require(parts.size >= 3) { "capability key 至少三段: $raw" }
        val vSeg = parts.last()
        require(vSeg.startsWith("v")) { "capability key 必须以 .v<N> 结尾: $raw" }
        major = vSeg.drop(1).toIntOrNull()
            ?: throw IllegalArgumentException("版本段不是整数: $raw")
        kind = Kind.from(parts[parts.size - 2])
            ?: throw IllegalArgumentException("未知 capability 类别: ${parts[parts.size - 2]} ($raw)")
    }

    enum class Kind(val token: String) {
        QUERY("query"), ACTION("action"), EVENT("event"), CARD("card");

        companion object {
            fun from(t: String) = entries.firstOrNull { it.token == t }
        }
    }

    override fun toString() = raw
}

/**
 * 跨模块只传稳定引用，不传另一模块的完整内部对象（设计 3.5 节）。
 *
 * 这样一个模块内部 schema 变化时，消费者不会被迫同时升级；
 * 且消费者读取时会**重新做授权与新鲜度检查**。
 */
data class ResourceRef(
    val kind: String,
    val id: String,
    val version: String? = null,
    val scope: String? = null,
    val expiresAt: String? = null,
)

/** 分发档位。`app-store` 的依赖图里**物理上**不能出现未获准的模块，不是运行时开关。 */
enum class Distribution { ALLOWED, REVIEW_REQUIRED, FORBIDDEN }

/** required capability 缺失时的行为——manifest 必须显式声明，不留隐式默认。 */
enum class OnMissingRequirement { REFUSE_START, DEGRADE }

sealed class KernelError(message: String) : Exception(message) {
    class DuplicateProvider(val key: CapabilityKey, val a: String, val b: String) :
        KernelError("capability $key 被 $a 与 $b 重复提供，且无优先级")

    class MissingRequirement(val module: String, val key: CapabilityKey) :
        KernelError("模块 $module 依赖的 $key 无人提供")

    class VersionMismatch(val module: String, val key: CapabilityKey, val provided: Int) :
        KernelError("模块 $module 要 $key（主版本 ${key.major}），实际提供主版本 $provided")

    class DependencyCycle(val chain: List<String>) :
        KernelError("模块依赖成环: ${chain.joinToString(" -> ")}")

    class NotDistributable(val module: String, val shell: String) :
        KernelError("模块 $module 未获准进入 $shell 的依赖图")

    class WildcardSubscription(val module: String) :
        KernelError("模块 $module 使用了通配订阅——每项订阅必须在 manifest 里显式声明")

    /** manifest 自身就不自洽。放在最前面炸，因为后面的校验建立在 manifest 可信之上。 */
    class ManifestInvalid(val problems: List<String>) :
        KernelError("模块 manifest 不合法:\n  - " + problems.joinToString("\n  - "))
}

// ── 以下为 2026-08-19 扩展：把「插件式扩展」的分档变成类型，而不是文档里的一段话 ──

/**
 * 扩展档位。owner 要的是「模块中心点一下就多一个能力，不用重装 APK」。
 * 能不能做到，**完全取决于这个能力落在哪一档**——所以它必须是模块 manifest 的必填字段，
 * 而不是事后解释。分档依据见
 * `docs/architecture.md`。
 *
 * 排序有意义：序号越大，越接近「必须重新发版」。
 */
enum class ExtensionTier(val ordinalTier: Int, val hotLoadable: Boolean, val why: String) {
    /** T0 服务端 connector：能力实现全在服务端，客户端只用已内置的通用渲染。真·热插拔。 */
    SERVER_CONNECTOR(0, true, "实现在服务端，客户端零改动"),

    /** T1 server-driven card：新增界面，但只能组合客户端已内置的组件词汇表。布局可热加，组件不行。 */
    SERVER_DRIVEN_CARD(1, true, "只重排已内置组件，不引入新组件"),

    /** T2 声明式 workflow 模板：新增跨模块编排，不新增能力。签名下发，受限 DSL。 */
    SERVER_WORKFLOW(2, true, "只编排已注册 capability，不新增 capability"),

    /**
     * T3 编译期功能模块的按需交付（Play Feature Delivery 一类）。
     * **它不是运行时下载任意代码**：同一次构建、同一签名、审核时已见过全部代码，
     * 只是把安装时机推后。可用性取决于分发渠道，见分档文档 §四。
     */
    DEFERRED_COMPILED_FEATURE(3, true, "同签名编译期产物延迟安装；依赖分发渠道支持"),

    /**
     * T4 必须重新发版。新增 Android 权限、新的 foreground service type、新的原生 SDK、
     * 新的 UI 组件 primitive、targetSdk 升级都落在这一档——
     * **因为权限写在 APK 的 manifest 里，运行时无法新增。这是平台硬约束，不是本项目的选择。**
     */
    SIGNED_APP_RELEASE(4, false, "需要新的 manifest 声明或新的原生代码，必须重新签名发版");

    companion object {
        fun from(token: String): ExtensionTier? =
            entries.firstOrNull { it.name.equals(token.replace('-', '_'), ignoreCase = true) }
    }
}

/**
 * 数据敏感级别。它决定的不是「UI 上标不标红」，而是**上传通道、静态加密和可读方**这三件
 * 必须先定的事（`docs/development-plan.zh-CN.md` §六又四分之三 P7 ①「风险」条）。
 */
enum class Sensitivity(val token: String, val gateRequired: Boolean) {
    NONE("none", false),
    PERSONAL_SCHEDULE("personal-schedule", false),
    RECORDING_AUDIO("recording-audio", true),
    PRECISE_LOCATION("precise-location", true),
    HEALTH("health", true),
    SCREEN_CONTENT("screen-content", true),
    OWNER_FILES("owner-files", true),
    CAMPUS_CREDENTIAL("campus-credential", true);

    companion object {
        fun from(token: String): Sensitivity? = entries.firstOrNull { it.token == token }
    }
}

/**
 * 敏感数据的门禁状态。P5（brain 静态加密 + 网关唯一入口）尚未落地，
 * 威胁模型（LUKS 还是 app 层加密）也还没拍板，所以这里**不允许出现 `PASSED`**——
 * 没有的门不能写成过了。
 */
enum class DataGateStatus(val token: String) {
    /** 不涉及敏感数据。 */
    NOT_APPLICABLE("not-applicable"),
    /** 已声明通道与可读方，但等 P5 拍板；功能可以先写，**数据不能先上传**。 */
    BLOCKED_ON_P5("blocked-on-p5"),
    /** owner 已就该模块单独批准通道与可读方（需要 receipt）。 */
    OWNER_APPROVED("owner-approved");

    companion object {
        fun from(token: String): DataGateStatus? = entries.firstOrNull { it.token == token }
    }
}
