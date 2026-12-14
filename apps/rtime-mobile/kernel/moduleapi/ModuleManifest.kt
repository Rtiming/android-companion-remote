// SPDX-License-Identifier: AGPL-3.0-only
//
// core/module-api：模块 manifest 与磁盘发现。对应设计文档 4.1 节。
//
// **本文件是「新增模块只增不改」的实现处**：
// manifest 从磁盘上的 `modules/<层>/<id>/module.json` 读，不是写死在内核里。
// 新增一块积木 = 新建一个目录 + 一份 module.json；**内核一行不改**。
// （`app-store` 是唯一例外，它要一份显式白名单——那是审核门，不是遗漏，见 shells/。）
package rtime.mobile.kernel

import java.io.File

/** 模块所在层。层是**依赖方向**的载体，不只是目录名，见 module-contracts.json。 */
enum class ModuleLayer(val token: String) {
    FEATURE("feature"),
    ADAPTER("adapter");

    companion object {
        fun from(token: String): ModuleLayer? = entries.firstOrNull { it.token == token }
    }
}

/** 模块的实现状态。**不允许含糊**：没写的就是没写，不能靠文档口气蒙混。 */
enum class ModuleStatus(val token: String, val hasRunnableCode: Boolean) {
    /** 只有 manifest 和边界文档，一行实现都没有。 */
    RESERVED("reserved", false),
    /** 有可跑的原型，合同未冻结。 */
    SPIKE("spike", true),
    /** 合同已冻结、有测试。 */
    IMPLEMENTED("implemented", true);

    companion object {
        fun from(token: String): ModuleStatus? = entries.firstOrNull { it.token == token }
    }
}

/**
 * 敏感数据的落点声明。
 *
 * 仓库口径要求派生产物「落点、schema、谁消费——三件先定，再写代码」
 * （`docs/data-pipeline-norms.zh-CN.md`）。这三件在这里是**必填字段**，
 * 不是 README 里的一段话——敏感模块少填一项，装配就失败。
 */
data class DataDeclaration(
    val sensitivity: Sensitivity,
    /** 落点：派生产物存到哪。敏感模块必填。 */
    val landingZone: String? = null,
    /** schema：这批数据的格式定义在哪。敏感模块必填。 */
    val schemaRef: String? = null,
    /** 谁消费：允许读这批数据的消费者。敏感模块必填且不得为空。 */
    val readableBy: List<String> = emptyList(),
    /** 上传通道。敏感模块必填。 */
    val uploadChannel: String? = null,
    /** 静态加密现状。P5 未落地前只能是 `blocked-on-p5` 或 owner 单独批准。 */
    val gate: DataGateStatus = DataGateStatus.NOT_APPLICABLE,
    /** 本地保留策略。 */
    val localRetention: String? = null,
) {
    /** 敏感数据的必填检查。返回缺失项，空列表表示齐了。 */
    fun missingRequiredFields(): List<String> {
        if (!sensitivity.gateRequired) return emptyList()
        val miss = mutableListOf<String>()
        if (landingZone.isNullOrBlank()) miss += "data.landing_zone（落点）"
        if (schemaRef.isNullOrBlank()) miss += "data.schema_ref（schema）"
        if (readableBy.isEmpty()) miss += "data.readable_by（谁消费）"
        if (uploadChannel.isNullOrBlank()) miss += "data.upload_channel（上传通道）"
        if (gate == DataGateStatus.NOT_APPLICABLE) miss += "data.gate（P5 门禁状态）"
        return miss
    }
}

/** 模块 manifest —— 装配合同。字段对应设计 4.1 节那份 YAML，外加分档与数据落点。 */
data class ModuleManifest(
    val id: String,
    val version: String,
    val layer: ModuleLayer = ModuleLayer.FEATURE,
    val status: ModuleStatus = ModuleStatus.RESERVED,
    /**
     * 扩展档位。**必填**，因为它直接回答 owner 的问题：
     * 这个能力将来加进来要不要重装 App。见 ExtensionTier。
     */
    val extensionTier: ExtensionTier = ExtensionTier.SIGNED_APP_RELEASE,
    val runtime: Set<String> = setOf("android"),
    val distributionInternal: Distribution = Distribution.ALLOWED,
    val distributionStore: Distribution = Distribution.REVIEW_REQUIRED,
    val distributionAdmin: Distribution = Distribution.FORBIDDEN,
    val provides: Set<CapabilityKey> = emptySet(),
    val requires: Set<CapabilityKey> = emptySet(),
    /** 显式订阅列表。**通配订阅被拒绝**——见 CapabilityRegistry.assemble。 */
    val subscribes: Set<CapabilityKey> = emptySet(),
    val androidPermissions: Set<String> = emptySet(),
    val foregroundServiceTypes: Set<String> = emptySet(),
    val data: DataDeclaration = DataDeclaration(Sensitivity.NONE),
    val onMissingRequirement: OnMissingRequirement = OnMissingRequirement.REFUSE_START,
    /** 提供方优先级：同一 capability 有多个提供者时用它裁决，缺省则视为冲突。 */
    val priority: Int? = null,
    /** manifest 文件所在目录，磁盘发现时填；手写 manifest 为 null。 */
    val sourceDir: String? = null,
) {
    init {
        require(id.isNotBlank()) { "模块 id 不能为空" }
        require("*" !in id) { "模块 id 不得含通配符" }
        require(id.matches(Regex("[a-z0-9]+([.-][a-z0-9]+)*"))) {
            "模块 id 只允许小写字母数字与 . - 分隔: $id"
        }
    }

    /** Kotlin 包名约定：`rtime.mobile.module.<id 的 . 与 - 换成 _>`。契约门按这个判越界。 */
    val packageName: String get() = "rtime.mobile.module." + id.replace('.', '_').replace('-', '_')

    /**
     * manifest 自身的一致性检查。这些是**能在没有真机、没有 Gradle 时就判红**的部分，
     * 所以它们必须在这里，而不是留给「上线前人工复核」。
     */
    fun selfCheck(): List<String> {
        val errs = mutableListOf<String>()

        errs += data.missingRequiredFields().map { "模块 $id 敏感数据缺声明: $it" }

        // 声明了 Android 权限或 FGS type，就不可能是热加的档位——权限写在 APK manifest 里。
        val needsRelease = androidPermissions.isNotEmpty() || foregroundServiceTypes.isNotEmpty()
        if (needsRelease && extensionTier.hotLoadable &&
            extensionTier != ExtensionTier.DEFERRED_COMPILED_FEATURE
        ) {
            errs += "模块 $id 声明了 Android 权限/FGS type，却标成可热加的 ${extensionTier.name}；" +
                "权限只能随签名包下发，档位应为 SIGNED_APP_RELEASE 或 DEFERRED_COMPILED_FEATURE"
        }

        // 声明为 store 可分发，却带 gateRequired 的敏感数据 —— 这是审核就绪的红线。
        if (distributionStore == Distribution.ALLOWED && data.sensitivity.gateRequired) {
            errs += "模块 $id 携带敏感数据 ${data.sensitivity.token}，不得直接标为 store ALLOWED；" +
                "公开发行须单独过权限/隐私/审核门"
        }

        // reserved 状态不允许提供 capability —— 否则别的模块会依赖一个不存在的实现。
        if (status == ModuleStatus.RESERVED && provides.isNotEmpty()) {
            errs += "模块 $id 状态是 reserved（无实现），却声明 provides ${provides.map { it.raw }}；" +
                "预留接入点不能提供能力"
        }

        // FGS type 必须与权限对得上，这是 Android 14+ 的硬要求。
        val fgsPermissionMap = mapOf(
            "microphone" to "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "location" to "android.permission.FOREGROUND_SERVICE_LOCATION",
            "connectedDevice" to "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE",
            "dataSync" to "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
            "specialUse" to "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
            "health" to "android.permission.FOREGROUND_SERVICE_HEALTH",
        )
        for (t in foregroundServiceTypes) {
            val perm = fgsPermissionMap[t]
                ?: run { errs += "模块 $id 使用未知 FGS type: $t"; continue }
            if (perm !in androidPermissions) {
                errs += "模块 $id 声明 FGS type $t 但没有声明 $perm（Android 14+ 要求）"
            }
        }
        return errs
    }

    companion object {
        /** 从一份 `module.json` 读取 manifest。缺字段直接抛——见 Json 顶部的理由。 */
        fun fromJson(root: Json, sourceDir: String? = null): ModuleManifest {
            fun keys(node: Json?, field: String): Set<CapabilityKey> =
                node?.strList()?.map { CapabilityKey(it) }?.toSet()
                    ?: emptySet<CapabilityKey>().also { require(node == null) { "$field 形状错误" } }

            val dataNode = root["data"]
            val sensToken = dataNode?.get("sensitivity")?.str() ?: "none"
            val sensitivity = Sensitivity.from(sensToken)
                ?: throw IllegalArgumentException("未知 sensitivity: $sensToken")
            val gateToken = dataNode?.get("gate")?.str() ?: "not-applicable"
            val gate = DataGateStatus.from(gateToken)
                ?: throw IllegalArgumentException("未知 data.gate: $gateToken")

            val tierToken = root.required("extension_tier").str()
            val tier = ExtensionTier.from(tierToken)
                ?: throw IllegalArgumentException("未知 extension_tier: $tierToken")

            return ModuleManifest(
                id = root.required("id").str(),
                version = root.required("version").str(),
                layer = ModuleLayer.from(root.required("layer").str())
                    ?: throw IllegalArgumentException("未知 layer"),
                status = ModuleStatus.from(root.required("status").str())
                    ?: throw IllegalArgumentException("未知 status"),
                extensionTier = tier,
                runtime = (root["runtime"]?.strList() ?: listOf("android")).toSet(),
                distributionInternal = distribution(root, "internal", Distribution.ALLOWED),
                distributionStore = distribution(root, "store", Distribution.REVIEW_REQUIRED),
                distributionAdmin = distribution(root, "admin_bridge", Distribution.FORBIDDEN),
                provides = keys(root["provides"], "provides"),
                requires = keys(root["requires"], "requires"),
                subscribes = keys(root["subscribes"], "subscribes"),
                androidPermissions = (root["android"]?.get("permissions")?.strList() ?: emptyList()).toSet(),
                foregroundServiceTypes =
                    (root["android"]?.get("foreground_service_types")?.strList() ?: emptyList()).toSet(),
                data = DataDeclaration(
                    sensitivity = sensitivity,
                    landingZone = dataNode?.get("landing_zone")?.str(),
                    schemaRef = dataNode?.get("schema_ref")?.str(),
                    readableBy = dataNode?.get("readable_by")?.strList() ?: emptyList(),
                    uploadChannel = dataNode?.get("upload_channel")?.str(),
                    gate = gate,
                    localRetention = dataNode?.get("local_retention")?.str(),
                ),
                onMissingRequirement = when (root["on_missing_requirement"]?.str() ?: "refuse_start") {
                    "refuse_start" -> OnMissingRequirement.REFUSE_START
                    "degrade" -> OnMissingRequirement.DEGRADE
                    else -> throw IllegalArgumentException("未知 on_missing_requirement")
                },
                priority = root["priority"]?.int(),
                sourceDir = sourceDir,
            )
        }

        private fun distribution(root: Json, lane: String, default: Distribution): Distribution {
            val t = root["distribution"]?.get(lane)?.str() ?: return default
            return when (t) {
                "allowed" -> Distribution.ALLOWED
                "review_required" -> Distribution.REVIEW_REQUIRED
                "forbidden" -> Distribution.FORBIDDEN
                else -> throw IllegalArgumentException("未知 distribution.$lane: $t")
            }
        }
    }
}

/**
 * 磁盘发现：扫 `modules/<层>/<id>/module.json`。
 *
 * 这就是「像装插件一样扩展」在**仓库层面**的落法——加一块积木不需要动内核，
 * 也不需要在某个中心列表里登记（`app-store` 除外，那是审核门）。
 */
object ModuleRepository {

    const val MANIFEST_NAME = "module.json"

    /** 扫描一个 `modules/` 根目录，按 id 排序返回。读不动的 manifest 直接抛。 */
    fun discover(modulesRoot: File): List<ModuleManifest> {
        require(modulesRoot.isDirectory) { "不是目录: $modulesRoot" }
        val out = mutableListOf<ModuleManifest>()
        modulesRoot.listFiles()?.sortedBy { it.name }?.forEach { layerDir ->
            if (!layerDir.isDirectory) return@forEach
            val layer = ModuleLayer.from(layerDir.name)
                ?: throw IllegalArgumentException("modules/ 下出现未知层目录: ${layerDir.name}")
            layerDir.listFiles()?.sortedBy { it.name }?.forEach { modDir ->
                if (!modDir.isDirectory) return@forEach
                val mf = File(modDir, MANIFEST_NAME)
                require(mf.isFile) { "模块目录缺 $MANIFEST_NAME: ${modDir.path}" }
                val m = ModuleManifest.fromJson(Json.parse(mf.readText()), modDir.path)
                require(m.layer == layer) {
                    "模块 ${m.id} 声明 layer=${m.layer.token}，却放在 ${layerDir.name}/ 下"
                }
                require(modDir.name == m.id.replace('.', '-')) {
                    "模块目录名 ${modDir.name} 与 id ${m.id} 不一致（约定：id 的 . 换成 -）"
                }
                out += m
            }
        }
        return out.sortedBy { it.id }
    }
}
