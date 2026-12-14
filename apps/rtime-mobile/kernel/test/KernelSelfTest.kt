// SPDX-License-Identifier: AGPL-3.0-only
//
// 内核自测。重点在**护栏能不能挡住违规**，不在「跑通了」。
//
// 最后一段会按磁盘上的 module.json 发现所有模块，反射调用各自的 moduleTests()。
// 有实现却没有自测的模块**判红**——不给「先写代码后补测试」留口子。
package rtime.mobile.kernel

import java.io.File

private fun mod(
    id: String,
    provides: Set<String> = emptySet(),
    requires: Set<String> = emptySet(),
    store: Distribution = Distribution.ALLOWED,
    priority: Int? = null,
    onMissing: OnMissingRequirement = OnMissingRequirement.REFUSE_START,
    status: ModuleStatus = ModuleStatus.IMPLEMENTED,
    tier: ExtensionTier = ExtensionTier.SERVER_CONNECTOR,
    permissions: Set<String> = emptySet(),
    fgs: Set<String> = emptySet(),
    data: DataDeclaration = DataDeclaration(Sensitivity.NONE),
) = ModuleManifest(
    id = id, version = "0.0.1", status = status, extensionTier = tier,
    provides = provides.map { CapabilityKey(it) }.toSet(),
    requires = requires.map { CapabilityKey(it) }.toSet(),
    distributionStore = store, priority = priority, onMissingRequirement = onMissing,
    androidPermissions = permissions, foregroundServiceTypes = fgs, data = data,
)

private fun repoRoot(): File {
    // 从当前工作目录往上找 apps/rtime-mobile/modules，测试不依赖从哪个目录启动
    var d: File? = File(".").absoluteFile
    while (d != null) {
        val c = File(d, "apps/rtime-mobile/modules")
        if (c.isDirectory) return d
        if (File(d, "modules").isDirectory && File(d, "kernel").isDirectory) return d.parentFile.parentFile
        d = d.parentFile
    }
    throw IllegalStateException("找不到 apps/rtime-mobile/modules，请在仓库内运行")
}

fun main() {
    T.section("CapabilityKey")
    T.check("解析类别与主版本") {
        val k = CapabilityKey("recording.upload.action.v1")
        require(k.kind == CapabilityKey.Kind.ACTION && k.major == 1)
    }
    T.expect<IllegalArgumentException>("拒绝未知类别") { CapabilityKey("a.b.frobnicate.v1") }
    T.expect<IllegalArgumentException>("拒绝缺版本段") { CapabilityKey("a.b.query") }

    T.section("Action 状态机")
    T.check("低风险可 PREVIEWED -> APPROVED") {
        val p = ActionPlan(CapabilityKey("x.y.action.v1"), RiskLevel.LOW, "k")
        p.transitionTo(ActionState.PLANNED)
        p.transitionTo(ActionState.PREVIEWED)
        p.transitionTo(ActionState.APPROVED)
        require(p.state == ActionState.APPROVED)
    }
    T.expect<IllegalStateException>("高风险不得跳过 owner 审批") {
        val p = ActionPlan(CapabilityKey("recording.original.delete.action.v1"), RiskLevel.HIGH, "k")
        p.transitionTo(ActionState.PLANNED)
        p.transitionTo(ActionState.PREVIEWED)
        p.transitionTo(ActionState.APPROVED)   // ← 必须炸
    }
    T.expect<IllegalStateException>("非法跳转被拒") {
        ActionPlan(CapabilityKey("x.y.action.v1"), RiskLevel.NONE, "k")
            .transitionTo(ActionState.APPLIED)
    }
    T.expect<IllegalStateException>("终态不可再转") {
        val p = ActionPlan(CapabilityKey("x.y.action.v1"), RiskLevel.NONE, "k")
        p.transitionTo(ActionState.PLANNED); p.transitionTo(ActionState.FAILED)
        p.transitionTo(ActionState.APPLIED)
    }
    T.expect<IllegalArgumentException>("ActionPlan 只收 action 类") {
        ActionPlan(CapabilityKey("x.y.query.v1"), RiskLevel.NONE, "k")
    }

    T.section("Capability Registry")
    T.check("正常装配") {
        val a = CapabilityRegistry(listOf(
            mod("p", provides = setOf("s.t.query.v1")),
            mod("c", requires = setOf("s.t.query.v1")),
        )).assemble("app-internal")
        require(a.started.containsAll(listOf("p", "c"))) { a.started.toString() }
    }
    T.expect<KernelError.DuplicateProvider>("重复提供且无优先级 -> 报错") {
        CapabilityRegistry(listOf(
            mod("a", provides = setOf("s.t.query.v1")),
            mod("b", provides = setOf("s.t.query.v1")),
        )).assemble("app-internal")
    }
    T.check("有优先级时高者胜出") {
        val a = CapabilityRegistry(listOf(
            mod("a", provides = setOf("s.t.query.v1"), priority = 1),
            mod("b", provides = setOf("s.t.query.v1"), priority = 5),
        )).assemble("app-internal")
        require(a.providers[CapabilityKey("s.t.query.v1")] == "b")
    }
    T.expect<KernelError.MissingRequirement>("缺依赖且声明拒启动") {
        CapabilityRegistry(listOf(mod("c", requires = setOf("no.body.query.v1")))).assemble("app-internal")
    }
    T.check("缺依赖但声明降级 -> 启动并记降级项") {
        val a = CapabilityRegistry(listOf(
            mod("c", requires = setOf("no.body.query.v1"), onMissing = OnMissingRequirement.DEGRADE)
        )).assemble("app-internal")
        require("c" in a.started && a.degraded["c"]!!.isNotEmpty())
    }
    T.expect<KernelError.VersionMismatch>("主版本不匹配 -> 报错") {
        CapabilityRegistry(listOf(
            mod("p", provides = setOf("s.t.query.v2")),
            mod("c", requires = setOf("s.t.query.v1")),
        )).assemble("app-internal")
    }
    T.expect<KernelError.DependencyCycle>("循环依赖被检出") {
        CapabilityRegistry(listOf(
            mod("a", provides = setOf("x.a.query.v1"), requires = setOf("x.b.query.v1")),
            mod("b", provides = setOf("x.b.query.v1"), requires = setOf("x.a.query.v1")),
        )).assemble("app-internal")
    }

    T.section("manifest 自检（不用真机、不用 Gradle 就能判红的部分）")
    T.expect<KernelError.ManifestInvalid>("声明了权限却标成可热加档位 -> 报错") {
        CapabilityRegistry(listOf(mod("bad",
            tier = ExtensionTier.SERVER_CONNECTOR,
            permissions = setOf("android.permission.RECORD_AUDIO")))).assemble("app-internal")
    }
    T.expect<KernelError.ManifestInvalid>("FGS type 没有配套权限 -> 报错") {
        CapabilityRegistry(listOf(mod("bad",
            tier = ExtensionTier.SIGNED_APP_RELEASE,
            permissions = setOf("android.permission.RECORD_AUDIO"),
            fgs = setOf("microphone")))).assemble("app-internal")
    }
    T.expect<KernelError.ManifestInvalid>("敏感数据缺落点/schema/谁消费 -> 报错") {
        CapabilityRegistry(listOf(mod("bad",
            tier = ExtensionTier.SIGNED_APP_RELEASE,
            data = DataDeclaration(Sensitivity.PRECISE_LOCATION)))).assemble("app-internal")
    }
    T.expect<KernelError.ManifestInvalid>("敏感模块直接标 store ALLOWED -> 报错") {
        CapabilityRegistry(listOf(mod("bad",
            tier = ExtensionTier.SIGNED_APP_RELEASE, store = Distribution.ALLOWED,
            data = DataDeclaration(Sensitivity.HEALTH, "z", "s", listOf("owner"), "gw",
                DataGateStatus.BLOCKED_ON_P5)))).assemble("app-internal")
    }
    T.expect<KernelError.ManifestInvalid>("reserved 模块声明 provides -> 报错") {
        CapabilityRegistry(listOf(mod("resv",
            status = ModuleStatus.RESERVED, provides = setOf("a.b.query.v1")))).assemble("app-internal")
    }

    T.section("分发门（这条是审核就绪的核心）")
    T.expect<KernelError.NotDistributable>("未获准模块进不了 app-store 依赖图") {
        CapabilityRegistry(listOf(mod("recorder", store = Distribution.FORBIDDEN)))
            .assemble(Shell.store(setOf("recorder")))
    }
    T.check("同一模块在 app-internal 里可用") {
        val a = CapabilityRegistry(listOf(mod("recorder", store = Distribution.FORBIDDEN)))
            .assemble("app-internal")
        require("recorder" in a.started)
    }
    T.check("store 白名单与模块分发档位是两道独立的门") {
        // 模块自己 store=ALLOWED，但不在白名单里 —— 照样进不去
        val a = CapabilityRegistry(listOf(
            mod("allowed-but-unlisted", store = Distribution.ALLOWED),
            mod("listed", store = Distribution.ALLOWED),
        )).assemble(Shell.store(setOf("listed")))
        require(a.started == listOf("listed")) { a.started.toString() }
    }
    T.check("internal 自动收录，不需要白名单登记") {
        val a = CapabilityRegistry(listOf(mod("x"), mod("y"))).assemble(Shell.internal())
        require(a.started.containsAll(listOf("x", "y")))
    }

    T.section("Card：server-driven UI 的边界")
    val actions = setOf(CapabilityKey("reminder.create.action.v1"))
    T.check("合法卡片通过") {
        val c = CardSpec("timeline_item.v1", listOf(
            CardSlot(CardComponent.TITLE, mapOf("text" to "课表变更")),
            CardSlot(CardComponent.SOURCE_FOOTNOTE, mapOf("source" to "campus", "freshness" to "2m")),
        ))
        require(c.validate(actions).isEmpty()) { c.validate(actions).map { it.why }.toString() }
    }
    T.check("未知卡片类型被拒——新增卡片类型要发版") {
        val c = CardSpec("brand.new.card.v1", listOf(
            CardSlot(CardComponent.SOURCE_FOOTNOTE, mapOf("source" to "x", "freshness" to "0"))))
        require(c.validate(actions).any { it is CardRejection.UnknownCardType })
    }
    T.check("疑似可执行内容被拒") {
        val c = CardSpec("timeline_item.v1", listOf(
            CardSlot(CardComponent.TEXT, mapOf("text" to "<script>fetch('/x')</script>")),
            CardSlot(CardComponent.SOURCE_FOOTNOTE, mapOf("source" to "x", "freshness" to "0"))))
        require(c.validate(actions).any { it is CardRejection.ExecutableContent })
    }
    T.check("引用未注册的 action 被拒") {
        val c = CardSpec("timeline_item.v1", listOf(
            CardSlot(CardComponent.ACTION_REF, emptyMap(), CapabilityKey("expense.submit.action.v1")),
            CardSlot(CardComponent.SOURCE_FOOTNOTE, mapOf("source" to "x", "freshness" to "0"))))
        require(c.validate(actions).any { it is CardRejection.UnregisteredAction })
    }
    T.check("展示事实的卡片缺来源脚注被拒") {
        val c = CardSpec("timeline_item.v1", listOf(CardSlot(CardComponent.TITLE, mapOf("text" to "x"))))
        require(c.validate(actions).any { it is CardRejection.MissingProvenance })
    }
    T.expect<IllegalArgumentException>("ACTION_REF 不能指向 query") {
        CardSlot(CardComponent.ACTION_REF, emptyMap(), CapabilityKey("a.b.query.v1"))
    }
    T.check("未知卡片降级成安全摘要，不尝试渲染") {
        val d = CardSpec("brand.new.card.v1", emptyList()).degradeToFallback("客户端版本过旧")
        require(d.type == "generic_summary.v1" && d.validate(actions).isEmpty())
    }

    T.section("Workflow：只能编排已注册 capability")
    val asm = CapabilityRegistry(listOf(
        mod("cal", provides = setOf("calendar.conflicts.query.v1")),
        mod("rem", provides = setOf("reminder.create.action.v1")),
    )).assemble("app-internal")

    val allow = setOf(
        CapabilityKey("calendar.conflicts.query.v1"),
        CapabilityKey("reminder.create.action.v1"),
    )
    fun wf(steps: List<WorkflowStep>, allowlist: Set<CapabilityKey> = allow) = WorkflowTemplate(
        id = "campus-class-change", version = 1,
        triggerEvent = CapabilityKey("campus.schedule.changed.event.v1"),
        steps = steps, capabilityAllowlist = allowlist,
    )
    val goodSteps = listOf(
        WorkflowStep("conflicts", StepKind.QUERY, CapabilityKey("calendar.conflicts.query.v1"),
            mapOf("ref" to Ref.parse("\$.event.data.schedule_ref"))),
        WorkflowStep("plan", StepKind.ACTION_PLAN, CapabilityKey("reminder.create.action.v1"),
            mapOf("at" to Ref.parse("\$.conflicts.suggested_time"))),
        WorkflowStep("approve", StepKind.AWAIT_APPROVAL, null, planStepId = "plan"),
        WorkflowStep("apply", StepKind.ACTION_APPLY, CapabilityKey("reminder.create.action.v1"),
            planStepId = "plan"),
    )
    T.check("完整两段式模板通过") {
        val v = wf(goodSteps).validate(asm)
        require(v.isEmpty()) { v.map { it.why }.toString() }
    }
    T.check("apply 没有对应审批 -> 违规") {
        val v = wf(goodSteps.filter { it.id != "approve" }).validate(asm)
        require(v.any { it is WorkflowViolation.ApplyWithoutApproval })
    }
    T.check("调用白名单外的 capability -> 违规") {
        val v = wf(goodSteps + WorkflowStep("x", StepKind.QUERY,
            CapabilityKey("location.session.fixes.query.v1"))).validate(asm)
        require(v.any { it is WorkflowViolation.NotInAllowlist })
    }
    T.check("调用装配里不存在的 capability -> 违规") {
        val k = CapabilityKey("expense.draft.query.v1")
        val v = wf(goodSteps + WorkflowStep("x", StepKind.QUERY, k), allow + k).validate(asm)
        require(v.any { it is WorkflowViolation.NotRegistered })
    }
    T.check("query 步骤引用 action 类 -> 违规") {
        val v = wf(listOf(WorkflowStep("q", StepKind.QUERY,
            CapabilityKey("reminder.create.action.v1")))).validate(asm)
        require(v.any { it is WorkflowViolation.KindMismatch })
    }
    T.check("引用不存在的步骤 -> 违规") {
        val v = wf(listOf(WorkflowStep("a", StepKind.QUERY,
            CapabilityKey("calendar.conflicts.query.v1"),
            mapOf("x" to Ref.parse("\$.nope.field"))))).validate(asm)
        require(v.any { it is WorkflowViolation.UnknownStepRef })
    }
    T.check("步骤成环被检出") {
        val v = wf(listOf(
            WorkflowStep("a", StepKind.QUERY, CapabilityKey("calendar.conflicts.query.v1"),
                mapOf("x" to Ref.parse("\$.b.y"))),
            WorkflowStep("b", StepKind.QUERY, CapabilityKey("calendar.conflicts.query.v1"),
                mapOf("y" to Ref.parse("\$.a.x"))),
        )).validate(asm)
        require(v.any { it is WorkflowViolation.Cycle })
    }
    T.check("新版扩大 capability 白名单 -> 判为静默扩权") {
        val prev = wf(goodSteps, allowlist = setOf(CapabilityKey("calendar.conflicts.query.v1")))
        val v = wf(goodSteps).validate(asm, previous = prev)
        require(v.any { it is WorkflowViolation.ScopeExpanded })
    }
    T.check("Ref 只认三种形状，其余当字面量") {
        require(Ref.parse("\$.event.data.x") is Ref.FromEvent)
        require(Ref.parse("\$.step1.out") is Ref.FromStep)
        require(Ref.parse("hello") is Ref.Literal)
    }
    T.expect<IllegalArgumentException>("引用路径不接受表达式字符") {
        Ref.parse("\$.event.data[0] + 1")
    }
    T.expect<IllegalArgumentException>("触发器不能是 query 类") {
        WorkflowTemplate("x", 1, CapabilityKey("a.b.query.v1"), emptyList(), emptySet())
    }

    T.section("模块中心：点一下到底会发生什么")
    val locMods = ModuleRepository.discover(File(repoRoot(), "apps/rtime-mobile/modules"))
    // 合成的敏感模块夹具：精确定位、数据门未过。公开仓不含定位模块，只用它验证模块中心的判定顺序。
    val loc = mod(
        "location.track", status = ModuleStatus.SPIKE, tier = ExtensionTier.SIGNED_APP_RELEASE,
        permissions = setOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.FOREGROUND_SERVICE_LOCATION"),
        fgs = setOf("location"),
        data = DataDeclaration(Sensitivity.PRECISE_LOCATION, landingZone = "fixture", schemaRef = "fixture",
            readableBy = listOf("owner"), uploadChannel = "fixture", gate = DataGateStatus.BLOCKED_ON_P5),
    )
    T.check("包里没有声明该权限 -> 需更新 App（服务端补不上）") {
        val app = InstalledApp("app-internal", setOf("location.track"), emptySet(), emptySet())
        val e = ModuleCatalog.stateOf(loc, app, null)
        require(e.state == CatalogState.NEEDS_APP_UPDATE) { e.state.toString() }
    }
    T.check("数据门排在运行时授权之前——顺序反了就会先做功能后补门") {
        val app = InstalledApp("app-internal", setOf("location.track"),
            loc.androidPermissions, emptySet())
        // 数据门先放行到 owner-approved 才轮得到权限判定，这里验的是顺序：门在前
        val e = ModuleCatalog.stateOf(loc, app, null)
        require(e.state == CatalogState.BLOCKED_ON_DATA_GATE) { e.state.toString() }
    }
    T.check("敏感模块数据门未过 -> 挡在数据门，不是「可用」") {
        val app = InstalledApp("app-internal", setOf("location.track"),
            loc.androidPermissions, loc.androidPermissions)
        val e = ModuleCatalog.stateOf(loc, app, null)
        require(e.state == CatalogState.BLOCKED_ON_DATA_GATE)
        require(loc.data.gate == DataGateStatus.BLOCKED_ON_P5)
    }
    T.check("T0 服务端 connector 不在包里也能立即启用") {
        val m = mod("campus.timetable", tier = ExtensionTier.SERVER_CONNECTOR)
        val app = InstalledApp("app-internal", emptySet(), emptySet(), emptySet())
        require(ModuleCatalog.stateOf(m, app, null).state == CatalogState.ENABLE_ON_SERVER)
    }
    T.check("T3 渠道不支持按需安装 -> 老实说需更新 App") {
        val m = mod("some.deferred", tier = ExtensionTier.DEFERRED_COMPILED_FEATURE)
        val app = InstalledApp("app-internal", emptySet(), emptySet(), emptySet(),
            supportsDeferredInstall = false)
        val e = ModuleCatalog.stateOf(m, app, null)
        require(e.state == CatalogState.NEEDS_APP_UPDATE) { e.state.toString() }
    }
    T.check("模块中心卡片自己也过 Card 白名单，没有特权") {
        val e = ModuleCatalog.stateOf(loc, InstalledApp("app-internal", emptySet(), emptySet(), emptySet()), null)
        val card = ModuleCatalog.toCard(e, "just now")
        require(card.validate(emptySet()).isEmpty()) { card.validate(emptySet()).map { it.why }.toString() }
    }

    T.section("磁盘发现：新增模块不改内核")
    T.check("modules/ 下的 module.json 全部可解析") {
        require(locMods.isNotEmpty())
        locMods.forEach { m -> require(m.selfCheck().isEmpty()) { "${m.id}: ${m.selfCheck()}" } }
        println("      发现 ${locMods.size} 个模块: ${locMods.joinToString { it.id }}")
    }
    T.check("真实 manifest 能装配出 app-internal") {
        val a = CapabilityRegistry(locMods).assemble(Shell.internal())
        require(a.started.isNotEmpty()) { a.started.toString() }
    }
    T.check("app-store 白名单为空时不装配任何敏感模块") {
        val a = CapabilityRegistry(locMods).assemble(Shell.store(emptySet()))
        require(a.started.isEmpty()) { a.started.toString() }
    }

    // ── 模块自测：按 module.json 发现，反射调用。有实现却没自测的模块判红 ──
    T.section("各模块自测（运行器不含模块名单）")
    for (m in locMods) {
        if (!m.status.hasRunnableCode) {
            println("  --  ${m.id} 状态 ${m.status.token}，无实现，跳过")
            continue
        }
        val cls = "${m.packageName}.ModuleTestsKt"
        try {
            Class.forName(cls).getMethod("moduleTests").invoke(null)
        } catch (e: ClassNotFoundException) {
            T.failures++
            println("FAIL  模块 ${m.id} 有实现（status=${m.status.token}）却没有 $cls.moduleTests()")
        } catch (e: Throwable) {
            T.failures++
            println("FAIL  模块 ${m.id} 自测抛异常: ${e.cause ?: e}")
        }
    }

    println()
    println(if (T.failures == 0) "PASSED: 0 failure(s)" else "FAILED: ${T.failures} failure(s)")
    if (T.failures > 0) kotlin.system.exitProcess(1)
}
