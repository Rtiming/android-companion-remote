# 使用说明

## 手机首次设置

1. 安装自己签名的APK，打开“Rtime 远控”。
2. “设置→连接配置”填写中继的HTTPS地址和本设备的设备令牌。
3. “授权→打开界面授权设置”，在系统无障碍设置里手动开启本应用；系统要求“允许受限设置”时，
   到应用信息页确认。
4. 允许通知；“授权→后台运行设置”允许忽略电池优化。小米、OPPO、vivo等ROM还需在应用设置里允许
   自启动、省电策略设为无限制。
5. “状态”页点“开启全天远控”，再进“设置→打开测试页”核对点击和输入。
6. 需要命令控制时先启动官方Shizuku，再“授权→管理命令控制→开启”，本次开机有效。
7. 远程亮屏、远程PIN解锁在“授权→后台待命”里单独开启，默认关闭。

设备走全局VPN时，建议把本应用设为直连中继，并把本应用和VPN应用都加入电池优化白名单，
否则深度休眠时可能连不上。

## 电脑端配置

操作端配置`~/.config/android-companion-remote/operator.json`（0600）：

```json
{"endpoint": "https://relay.example.com", "device": "phone", "token": "<操作端令牌>"}
```

直接用`control.py`：

```sh
python3 apps/rtime-mobile/tools/control.py status
printf '%s' '{}' | python3 apps/rtime-mobile/tools/control.py plan ui.foreground --args-file -
python3 apps/rtime-mobile/tools/control.py apply <返回的id> --approve
python3 apps/rtime-mobile/tools/control.py result <同一个id>
```

或者绑定客户端，得到带哈希校验的快捷入口`rtime-phone`：

```sh
python3 apps/rtime-mobile/tools/bind-client.py --device phone            # 预览
python3 apps/rtime-mobile/tools/bind-client.py --device phone --apply    # 写 client.json 并链接 ~/.local/bin/rtime-phone
rtime-phone status
rtime-phone doctor
```

多台设备：每台单独一个operator配置（`device`字段对应设备名），用`bind-client.py --device tablet
--operator-config <路径>`加进绑定；`rtime-phone --device tablet ...`或软链接名`rtime-tablet`选择设备。

## 常用命令

| 命令 | 作用 |
|---|---|
| `rtime-phone status` / `doctor` | 中继与设备状态、预检 |
| `rtime-phone commands` | 列出全部具名命令（与应用内“命令”页同源） |
| `rtime-phone do ui.snapshot` | 读界面树；之后`do ui.tap`、`do ui.text`需带快照号与节点号 |
| `rtime-phone apps` / `open <包名>` / `key BACK` | 应用清单、打开应用、系统按键（需Shizuku） |
| `rtime-phone files list|pull|push ...` | 共享存储文件读写 |
| `rtime-phone files send|received|fetch ...` | 普通文件收发 |
| `rtime-phone wake` / `unlock --pin-stdin` / `lock` | 远程亮屏、PIN解锁、锁屏 |
| `rtime-phone update` | 检查并安装应用更新 |
| `rtime-phone stop` | 关闭远控并撤销当前启用标识 |

截图走`plan ui.screenshot` → `apply` → `result <id> --image-out /绝对路径/x.jpg`，只新建文件不覆盖。
结果为`unknown`时只用`result <原ID>`继续查询，不要重新下发同一写动作。
