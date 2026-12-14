<!-- SPDX-License-Identifier: AGPL-3.0-only -->

# shells/：装配根

一个shell就是一个物理装配根。本仓只构建远控伴随应用（`admin_bridge` lane）：
`android/assemble.py`自动收录`modules/`下`distribution.admin_bridge = allowed`的模块，
不维护中心名单；权限从各模块的`module.json`合并进清单。

`app-store.modules.json`是公开发行壳的显式白名单，当前为空：进入应用商店的包漏收敏感能力的
代价远高于少一个功能，所以那条lane反过来要求逐项登记，且模块自身也要声明`distribution.store = allowed`。
