// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.privilege_shizuku

/** 参数只构造固定 argv，不经过 shell 字符串解释。 */
object AdminPolicy {
    // KEEP IN SYNC: deploy/bin/rtime-mobile-control CAPABILITIES; relay tests compare both modules.
    val capabilities = setOf("admin.status", "admin.packages", "admin.app_info", "admin.app_launch", "admin.app_stop", "admin.key")
    val queries = setOf("admin.status", "admin.packages", "admin.app_info")
    val screenOffCapabilities = setOf("admin.status", "admin.packages", "admin.app_info", "admin.app_stop")
    private val protected = setOf("android", "com.android.systemui", "com.android.settings", "com.miui.securitycenter", "com.miui.home", "com.android.phone", "site.rtime.mobile.control", "moe.shizuku.privileged.api")
    fun arguments(capability: String, args: Map<String, String>) {
        require(capability in capabilities) { "unsupported_command" }
        val keys = when (capability) {
            "admin.status", "admin.packages" -> emptySet()
            "admin.key" -> setOf("package", "key")
            else -> setOf("package")
        }
        require(args.keys == keys) { "invalid_arguments" }
        args["package"]?.let { require(it.length <= 240 && it.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))) { "invalid_package" } }
        if (capability == "admin.key") require(args["key"] in setOf("BACK", "HOME", "APP_SWITCH")) { "key_not_allowed" }
        if (capability == "admin.app_stop") require(args["package"] !in protected) { "protected_package" }
    }
    fun argv(capability: String, args: Map<String, String>, launchComponent: String? = null): List<String> {
        arguments(capability, args)
        return when (capability) {
            "admin.status" -> listOf("/system/bin/id")
            "admin.packages" -> listOf("/system/bin/pm", "list", "packages", "-3", "--user", "0")
            "admin.app_info" -> listOf("/system/bin/pm", "path", "--user", "0", args.getValue("package"))
            "admin.app_launch" -> {
                val component = requireNotNull(launchComponent) { "launcher_required" }
                val parts = component.split('/')
                require(parts.size == 2 && parts[0] == args.getValue("package") &&
                    parts[1].matches(Regex("[A-Za-z_.][A-Za-z0-9_.$]*"))) { "invalid_launcher" }
                listOf("/system/bin/am", "start", "--user", "0", "-n", component)
            }
            "admin.app_stop" -> listOf("/system/bin/am", "force-stop", "--user", "0", args.getValue("package"))
            "admin.key" -> listOf("/system/bin/input", "keyevent", "KEYCODE_"+args.getValue("key"))
            else -> error("unsupported_command")
        }
    }
}
