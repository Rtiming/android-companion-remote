<!-- SPDX-License-Identifier: AGPL-3.0-only -->

# remote.ui

设备所有者自用的远控指令与会话规则。Android无障碍、生命周期和联网适配在`admin-bridge`；
中继只路由具名请求，不执行shell。

权限、持久启用意图与传输会话三者分开：开启后全天待命，默认全部应用，也可自选范围；锁屏暂停，
解锁恢复；进程或设备重启后重建新的短期会话，不继承旧动作；关闭后停止连接和采集。
拒绝过期、错误epoch/session、未授权应用、未知命令、额外参数与密码字段。测试使用假时间和虚构包名，
不连接真实手机。

`RemotePolicy`负责参数与应用范围，`RemoteRecovery`负责退避、重建会话与停止分类；
`RemoteSettings`保存启用意图，`ControlTransport`只管传输和取消，`ControlSessionService`负责
可见待命与生命周期，`ControlAccessibility`负责界面执行。新能力沿具名命令和模块合同扩展，
不把任意shell加进通道。安全边界见`docs/security-model.md`。
