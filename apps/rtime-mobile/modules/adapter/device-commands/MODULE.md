<!-- SPDX-License-Identifier: AGPL-3.0-only -->

# device.commands

伴随应用的具名命令与文件资源合同。命令不接受shell、任意Intent、绝对路径或其他应用的私有数据。

- `device.diagnostics/logs`：本机状态与自有应用的有界日志。
- `files.list/stat/read`：只读访问共享存储（`shared`根映射`/storage/emulated/0`，`camera`根映射`DCIM/Camera`）。
  可显式列隐藏目录，拒绝`.`、`..`、绝对路径与符号链接；单目录最多20000条、100条一页，不自动递归。
  读文件每块256KiB，客户端校验源文件前后完整SHA、分块SHA和落盘读回，不覆盖本地文件。
- 写文件只到`Download/Rtime`下的单个新文件：64KiB块、16MiB上限，任务ID、完整SHA和总大小固定，
  完成时校验并独占创建，不删除或覆盖已有文件。
- `recording.*`命令需要同签名的配套录音应用，本仓未包含该应用，缺失时返回不可用。
- `device.app_info/auth_status/app_crashes`：读取指定包的版本、来源、自动填充/凭据服务声明，
  以及（需Shizuku授权）最近10分钟该进程的异常摘要；原始日志、账号、URL与认证数据不出手机。

读取需要有效远控会话、命令授权和亮屏解锁；锁屏与撤销立即生效。验证用纯JVM测试覆盖路径、分页、
块顺序、幂等重放、摘要与不覆盖，relay测试覆盖参数与范围。
