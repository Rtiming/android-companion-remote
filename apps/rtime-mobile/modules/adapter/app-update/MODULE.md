<!-- SPDX-License-Identifier: AGPL-3.0-only -->

# app.update：自有应用更新

让伴随应用在不接数据线、不在同一Wi-Fi的情况下，经一条指令或应用内按钮完成自更新。
不引入应用商店、root或任意安装命令。

## 合同与责任

- 本模块纯Kotlin负责包名白名单、不可变候选和降级拒绝；Android适配在`android-common`的
  UpdateStore/UpdateService/UpdateInstaller/UpdateActivity。Activity只展示与授权，服务负责下载，
  PackageInstaller负责系统安装。
- 发布入口`tools/release.py`只接收已签名APK，核对包名、版本与签名，生成`manifest.json`和按SHA-256
  命名的不可变文件。
- 更新源是编译期常量`UpdatePolicy.BASE`，默认值`https://updates.example.invalid/companion/`不可用，
  发布前必须改成自己的HTTPS发布目录。manifest schema=1，packages数组含package/version/code/bytes/sha256；
  APK地址由固定源和摘要派生，拒绝重定向、超限、损坏、错误包名或签名以及非递增版本。
- HTTPS只提供元数据真实性；安装前系统解析出的APK签名必须与当前应用完全一致。
- 每次更新先检查并预览，用户点击或已批准的远控指令固定目标和摘要，然后下载、系统确认、
  安装回执。收到命令不等于安装完成；取消、未知或断线都不自动重放。
- 任务单活动、本机私有保存；已提交的安装先查原session和已安装版本，不重复提交。

## 后台安装（可选）

装配根可提供`SilentUpdateBackend`（见`privilege.shizuku`）。`app.update_silent`沿用package+sha256的
精确候选、审批、下载和签名/版本校验，再经Shizuku UserService执行固定的
`cmd package install` argv：只允许白名单自有包、主用户、保留数据，不接受路径、额外flag、降级或raw shell。
权限不足时保留原任务并返回原因，不自动退回界面。结果不确定时保持unknown，只据已安装版本和签名恢复。
部分ROM会额外要求交互，这时静默路径返回失败或未知，不保证免确认。

## 验证

JVM自测用合成候选验证来源、大小、摘要、包名、签名、版本与幂等规则；Python测试验证发布产物和指令不重放。
真机上的下载、配置保留和重连需要各自验收。

参考：[PackageInstaller.Session.commit](https://developer.android.com/reference/android/content/pm/PackageInstaller.Session#commit(android.content.IntentSender))、
[setRequireUserAction](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams#setRequireUserAction(int))、
[Shizuku-API](https://github.com/RikkaApps/Shizuku-API)。
