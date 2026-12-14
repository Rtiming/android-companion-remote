<!-- SPDX-License-Identifier: AGPL-3.0-only -->

# privilege.shizuku

可选特权适配器，使用官方Shizuku API 13.1.5与shell UID 2000 UserService，无需root。
纯Kotlin负责具名命令与argv校验，Android Binder与权限适配在`admin-bridge`。

- 系统授权与本机“开启命令控制”分开：本次开机内有效，锁屏暂停，关闭远控即停止执行。
- 提供：状态、第三方应用清单、包安装路径、启动/停止指定应用、返回/主页/最近任务，以及
  `device.commands`的有界文件读写和自有进程警告日志。没有raw shell、root或任意Intent。
- 应用范围受远控范围限制，停止系统核心和自身权限组件会被拒绝。
- 每次执行前后探测权限；超时返回unknown，不重复执行。普通命令输出64KiB、进程8秒；
  后台安装专用入口（见`app.update`）60秒、8KiB。
- 依赖的URL、版本、哈希和许可证锁定在`android-dependencies.lock.json`。
