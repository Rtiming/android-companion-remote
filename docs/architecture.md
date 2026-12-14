# 架构

## 数据流

```text
电脑 operator CLI ──HTTPS──▶ 反向代理(TLS) ──▶ 中继 rtime-mobile-control(127.0.0.1:8794)
                                                    ▲
手机伴随应用 ControlSessionService ──HTTPS长轮询─────┘
```

中继不主动连接手机，也不执行任何命令；它只校验身份、保存短时请求与回执、在两端之间转交。
手机始终是出站连接，因此不需要公网IP、端口转发或同一局域网。

## 一次操作的生命周期

1. `plan`：操作端提交能力名与参数，中继校验参数白名单，返回60秒有效的计划ID。
2. `apply --approve`：显式批准后，中继把这条指令交给该设备当前会话。
3. 手机端再次检查：亮屏解锁、会话与epoch、应用范围、命令授权，然后执行一次。
4. `result <id>`：按原ID查回执。超时或断线时结果为`unknown`，只能继续查询原ID，不能生成新ID重发。

点击、输入、滚动必须带最近10秒内`ui.snapshot`返回的快照号与节点号；界面变化后重新读取，不按旧坐标猜。

## 会话

- 启用意图持久保存；传输会话30分钟自动轮换，锁屏暂停，解锁恢复。
- 中继重启后epoch改变，旧会话与旧回执全部失效，手机自动重连。
- 操作端`stop`撤销当前启用标识并持久化在`revocations.json`，中继重启也不会使它重新启用。

## 模块内核

`kernel/`是纯Kotlin/JVM，不依赖`android.*`，也不认识具体模块：

- `contract/`：能力键、资源引用、分发档位、敏感级别与数据门。
- `protocol/`：Query/Action状态机、事件信封，以及服务端驱动界面的卡片白名单。
- `moduleapi/`：`module.json`数据模型、磁盘发现、自检和能力注册表。
- `workflow/`：声明式编排、受限引用、两段式审批与扩权检测。
- `catalog/`：模块中心，说明一块能力在这台设备上启用会发生什么。

`modules/adapter/*`每个目录一块能力，必备`module.json`（装配合同）、`MODULE.md`（边界）、`src/`与`test/`：

| 模块 | 能力 |
|---|---|
| `remote.ui` | 界面查询与动作、会话规则 |
| `device.commands` | 具名设备命令与共享存储文件 |
| `file.transfer` | 用户选取或接收的普通文件 |
| `privilege.shizuku` | 可选的shell UID 2000后端 |
| `app.update` | 自有应用的校验更新与可选后台安装 |

`android/assemble.py`收录`distribution.admin_bridge = allowed`的模块，把它们的源码和权限合进
`admin-bridge/AndroidManifest.xml`，没有中心名单；`scripts/check-mobile-module-contracts.py`
在构建前检查依赖合同（`module-contracts.json`）。`tools/build.sh`在JVM上跑内核自测，并按`module.json`
反射调用每个模块的`moduleTests()`，有实现却没有自测的模块判失败。

## 目录命名

源码沿用原项目的`apps/rtime-mobile`、`rtime-mobile-control`、`rtime-phone`等名称和`site.rtime.mobile.control`
应用ID，便于与上游私有仓对照同步。自行分发时建议改应用ID并使用自己的签名。
