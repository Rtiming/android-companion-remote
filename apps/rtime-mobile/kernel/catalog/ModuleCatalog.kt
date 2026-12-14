// SPDX-License-Identifier: AGPL-3.0-only
//
// core/catalog：**模块中心**。
//
// owner 的原话是「我希望能用在软件中安装插件的显示」。这个文件就是那块界面背后的判定：
// 每一块积木在**当前这台手机、当前这个已安装的包**上，点一下会发生什么。
//
// 它存在的意义是把一句含糊的「都能装」拆成五种互斥的、机器判定的状态。
// 最要紧的是 NEEDS_APP_UPDATE：**已安装 APK 的 manifest 里没有的权限，服务端做什么都变不出来**。
// 这不是本项目保守，是 Android 的硬约束。模块中心必须如实显示它，而不是转圈等一个永远
// 不会成功的「安装」。
//
// 分档依据见 docs/architecture.md。
package rtime.mobile.kernel

/** 一块积木在当前设备上的可获得性。互斥，且每一种都有明确的下一步动作。 */
enum class CatalogState(val label: String, val nextAction: String) {
    /** 已经装配在当前包里、依赖齐、权限齐。 */
    ACTIVE("已启用", "无需操作"),

    /** T0/T1/T2：服务端一开就能用，客户端零改动。**owner 要的体验主要落在这里。** */
    ENABLE_ON_SERVER("可立即启用", "在模块中心点启用（服务端生效，不重装）"),

    /** T3：编译期功能模块的按需安装。同签名，但需要分发渠道支持，见分档文档 §四。 */
    DEFERRED_INSTALL("需按需安装", "下载该功能模块（同签名，不是下载任意代码）"),

    /** 代码已在包里，只差运行时授权。 */
    NEEDS_PERMISSION("需授权", "在该功能页按提示授权"),

    /** T4：已安装的包里根本没有这段代码或这条权限声明。**只能发版。** */
    NEEDS_APP_UPDATE("需更新 App", "等待新版本；服务端无法补上"),

    /** 敏感数据模块，通道/加密/可读方尚未过门。功能可以写，数据不能上传。 */
    BLOCKED_ON_DATA_GATE("等待数据门", "先过 P5 加密与网关口径，再启用"),

    /** 这个壳不装配它（例如公开版排除录音）。 */
    NOT_IN_THIS_SHELL("本版本不包含", "使用 owner 内部版"),
}

/**
 * 已安装包的事实快照。**这是判定的锚点**：它描述的是「用户手机上那个 APK 里到底有什么」，
 * 不是「服务端希望有什么」。
 */
data class InstalledApp(
    val shell: String,
    /** 这个签名包在编译期就带进来的模块 id。服务端改不了它。 */
    val compiledModuleIds: Set<String>,
    /** APK merged manifest 里声明的权限。**运行时无法新增**。 */
    val declaredPermissions: Set<String>,
    /** 用户已实际授予的权限（是 declaredPermissions 的子集）。 */
    val grantedPermissions: Set<String>,
    /** 当前分发渠道是否支持按需安装编译期功能模块（T3）。见分档文档 §四。 */
    val supportsDeferredInstall: Boolean = false,
    /** 当前渠道已可按需取得、但尚未安装的模块 id。 */
    val deferredAvailableModuleIds: Set<String> = emptySet(),
)

data class CatalogEntry(
    val moduleId: String,
    val tier: ExtensionTier,
    val state: CatalogState,
    /** 判定理由。UI 直接显示这句话——**不要让用户猜为什么装不上**。 */
    val reason: String,
)

object ModuleCatalog {

    /**
     * 给一个模块判状态。判定顺序有意义：先判「这个包里到底有没有」，再判权限，
     * 最后才判「服务端能不能开」——反过来会得出「服务端开了就有」的错误结论。
     */
    fun stateOf(m: ModuleManifest, app: InstalledApp, assembly: Assembly?): CatalogEntry {
        fun entry(s: CatalogState, why: String) = CatalogEntry(m.id, m.extensionTier, s, why)

        // ① 分发门：这个壳压根不该有它
        val dist = if (app.shell == "app-store") m.distributionStore else m.distributionInternal
        if (dist != Distribution.ALLOWED) {
            return entry(CatalogState.NOT_IN_THIS_SHELL,
                "模块 ${m.id} 在 ${app.shell} 的分发档位是 ${dist.name}，不在依赖图内")
        }

        // ② 权限门。放在很前面，因为它是**唯一一条服务端绝对无解的约束**。
        val missingDeclared = m.androidPermissions - app.declaredPermissions
        if (missingDeclared.isNotEmpty()) {
            return entry(CatalogState.NEEDS_APP_UPDATE,
                "已安装包的 manifest 没有声明 ${missingDeclared.joinToString("、")}；" +
                    "权限只能随签名包下发，服务端补不上")
        }

        // ③ 代码在不在这个包里
        val compiled = m.id in app.compiledModuleIds
        if (!compiled) {
            return when {
                m.extensionTier.hotLoadable && m.extensionTier != ExtensionTier.DEFERRED_COMPILED_FEATURE ->
                    entry(CatalogState.ENABLE_ON_SERVER,
                        "${m.extensionTier.name} 档：实现在服务端，客户端用已内置的通用渲染")

                m.extensionTier == ExtensionTier.DEFERRED_COMPILED_FEATURE &&
                    app.supportsDeferredInstall && m.id in app.deferredAvailableModuleIds ->
                    entry(CatalogState.DEFERRED_INSTALL,
                        "同一次构建的功能模块，可按需安装；签名与主包一致")

                m.extensionTier == ExtensionTier.DEFERRED_COMPILED_FEATURE ->
                    entry(CatalogState.NEEDS_APP_UPDATE,
                        "该模块按 T3 设计，但当前分发渠道不支持按需安装（见分档文档 §四），" +
                            "只能随新版本一起发")

                else ->
                    entry(CatalogState.NEEDS_APP_UPDATE,
                        "${m.extensionTier.name} 档：需要新的原生代码或 manifest 声明，必须发版")
            }
        }

        // ④ 数据门。代码在、权限在，但敏感数据的通道/加密/可读方还没过 P5。
        if (m.data.sensitivity.gateRequired && m.data.gate != DataGateStatus.OWNER_APPROVED) {
            return entry(CatalogState.BLOCKED_ON_DATA_GATE,
                "模块携带 ${m.data.sensitivity.token}，数据门状态为 ${m.data.gate.token}；" +
                    "先定上传通道、静态加密与可读方，再启用")
        }

        // ⑤ 运行时授权
        val notGranted = m.androidPermissions - app.grantedPermissions
        if (notGranted.isNotEmpty()) {
            return entry(CatalogState.NEEDS_PERMISSION,
                "还需授权 ${notGranted.joinToString("、")}；拒绝只影响本模块，不影响其它功能")
        }

        // ⑥ 装配结果
        val started = assembly?.started?.contains(m.id) ?: false
        val degraded = assembly?.degraded?.get(m.id)
        return when {
            degraded != null -> entry(CatalogState.ACTIVE,
                "已启用但降级：缺 ${degraded.joinToString("、") { it.raw }}")
            started -> entry(CatalogState.ACTIVE, "已装配并启动")
            else -> entry(CatalogState.NEEDS_APP_UPDATE,
                "模块在包里但未进入装配（依赖未满足且声明拒启动）")
        }
    }

    fun build(modules: List<ModuleManifest>, app: InstalledApp, assembly: Assembly?): List<CatalogEntry> =
        modules.map { stateOf(it, app, assembly) }.sortedBy { it.moduleId }

    /**
     * 把 catalog 投影成模块中心卡片。
     *
     * 走的是 CardSpec 那条**受白名单约束**的路——模块中心自己就是一个 server-driven
     * 界面的例子，它没有任何特权。
     */
    fun toCard(e: CatalogEntry, sourceFreshness: String): CardSpec = CardSpec(
        type = "module_catalog_entry.v1",
        slots = listOf(
            CardSlot(CardComponent.TITLE, mapOf("text" to e.moduleId)),
            CardSlot(CardComponent.STATUS_BADGE, mapOf(
                "state" to e.state.name, "label" to e.state.label)),
            CardSlot(CardComponent.KEY_VALUE, mapOf(
                "key" to "扩展档位", "value" to e.tier.name)),
            CardSlot(CardComponent.TEXT, mapOf("text" to e.reason)),
            CardSlot(CardComponent.KEY_VALUE, mapOf(
                "key" to "下一步", "value" to e.state.nextAction)),
            CardSlot(CardComponent.SOURCE_FOOTNOTE, mapOf(
                "source" to "module-catalog", "freshness" to sourceFreshness)),
        ),
    )
}
