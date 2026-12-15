# Android Remote

自托管的安卓远控：在**自己的**手机或平板上装一个伴随应用，它主动经HTTPS连到你自己运行的中继，
你在电脑上用命令行操作。不需要root，也不需要一直插线或保持ADB连接。

[English](README.md) · [架构](docs/architecture.md) · [安全模型](docs/security-model.md) ·
[部署中继](docs/deploy-relay.md) · [构建应用](docs/building.md) · [使用说明](docs/usage.md)

## 能做什么

- 无障碍界面控制：读当前应用与界面树、应用窗口截图（Android 14+）、点击、输入、滚动、返回/主页、打开允许的应用。
- 只有具名命令，没有shell：每个动作都是带参数校验的能力；中继只转发请求，自己不执行任何命令。
- 先计划、再批准、执行一次、按原ID查结果：超时记为`unknown`，不会重放写操作。
- 全天待命：熄屏、换网、进程被杀、重启后自动恢复；锁屏时暂停，可选远程亮屏、PIN解锁与锁屏。
- 可选Shizuku后端（shell UID 2000，无需root）：应用清单与启停、系统按键、共享存储有界读写、崩溃摘要、应用静默自更新。
- 文件收发：分块与整文件SHA-256校验。
- 多设备：一个中继，多台设备各用自己的设备令牌。

## 组成

| 路径 | 作用 |
|---|---|
| `apps/rtime-mobile/admin-bridge/` | 伴随应用（Kotlin）：会话服务、无障碍执行器、设置页 |
| `apps/rtime-mobile/android-common/` | Keystore加密的连接配置、自更新、共用界面 |
| `apps/rtime-mobile/kernel/`、`modules/` | 纯Kotlin模块内核和五个能力模块（合同与自测） |
| `apps/rtime-mobile/android/` | 不用Gradle的构建：`assemble.py`按模块清单合成源码与权限，`build.sh`编译、转dex并签名 |
| `apps/rtime-mobile/tools/` | 操作端命令行（`control.py`、`rtime-phone`）、客户端绑定、设备身份发放、发布打包 |
| `deploy/` | 中继（`rtime-mobile-control`，仅用Python标准库）与加固的systemd用户单元 |
| `scripts/`、`tests/` | 模块合同检查器与离线测试 |

## 快速上手

1. 中继：在手机能访问到的Linux主机上安装`deploy/bin/*`与systemd单元，发放一个操作端身份和一个设备身份，
   前面接TLS反向代理。见[部署中继](docs/deploy-relay.md)。
2. 应用：用自己的签名密钥构建APK（Android SDK加Android Studio自带的Kotlin编译器）。见[构建应用](docs/building.md)。
3. 手机：安装APK，填中继地址与设备令牌，在系统设置里亲自开启无障碍服务，再打开“全天远控”。见[使用说明](docs/usage.md)。
4. 电脑：写好操作端配置并绑定客户端，然后`rtime-phone status`、`rtime-phone do ui.snapshot`、`rtime-phone files list ...`。

## 使用边界

只用于你自己的设备。Android会让手机持有人看见每一项能力：无障碍服务必须在系统设置里手动开启，
待命以前台服务运行并常驻通知，随时可在通知里关闭。不要用它监控他人。

## 状态

0.1.0，从个人自用的私有项目中拆出。仓库于2026年12月由`android-companion-remote`改名而来，配置和状态目录仍是`~/.config/android-companion-remote`和`~/.local/state/android-companion-remote`。应用界面和大部分开发注释是中文。原项目里的录音、健康和定位功能不在本仓。
各厂商ROM的后台限制不同，长期待命和静默安装需要在每台设备上自行验证。

## 开发

```sh
uv sync --locked
uv run --locked python -m pytest tests -q
uv run --locked python scripts/check-mobile-module-contracts.py
ANDROID_STUDIO_APP=/path/to/Android\ Studio.app bash apps/rtime-mobile/tools/build.sh
```

许可证：AGPL-3.0-only，第三方声明见[NOTICE](NOTICE)。
