# 部署中继

中继是单个Python脚本加两个同目录辅助模块，只用标准库，适合跑在常开的Linux小主机上。

## 1. 安装文件

```sh
install -d -m 0700 ~/.local/bin ~/.config/android-companion-remote ~/.local/state/android-companion-remote/relay
install -m 0755 deploy/bin/rtime-mobile-control ~/.local/bin/
install -m 0644 deploy/bin/rtime_mobile_files.py deploy/bin/rtime_mobile_health.py ~/.local/bin/
install -d ~/.config/systemd/user
install -m 0644 deploy/systemd/user/rtime-mobile-control.service ~/.config/systemd/user/
```

## 2. 发放身份

每台设备一个设备令牌，另有一个操作端令牌：

```sh
python3 apps/rtime-mobile/tools/issue-device-identity.py phone
```

标准输出是一条可直接放进中继配置的`credentials`条目（只含SHA-256）；令牌明文写在一个0600临时文件里，
路径打印在标准错误。把令牌存进你的密码管理器，然后删除临时文件。操作端令牌可这样生成：

```sh
python3 -c 'import secrets,hashlib;t=secrets.token_urlsafe(32);print(t);print(hashlib.sha256(t.encode()).hexdigest())'
```

## 3. 中继配置

`~/.config/android-companion-remote/relay.json`，权限必须是0600：

```json
{
  "bind": "127.0.0.1",
  "credentials": [
    {"role": "operator", "sha256": "<操作端令牌的SHA-256>"},
    {"role": "device", "device": "phone", "sha256": "<设备令牌的SHA-256>"}
  ]
}
```

`bind`只能是回环地址或`100.64.0.0/10`内的地址（例如Tailscale给这台主机的地址）。需要超过8个身份时
加顶层整数`max_identities`。

```sh
chmod 600 ~/.config/android-companion-remote/relay.json
systemctl --user daemon-reload
systemctl --user enable --now rtime-mobile-control
loginctl enable-linger "$USER"   # 不登录也常驻
```

状态目录`~/.local/state/android-companion-remote/relay/`保存审计日志、`revocations.json`、文件收件箱和
诊断库；升级或迁移时保留整个目录。

## 4. TLS反向代理

手机只连HTTPS。以Caddy为例：

```text
relay.example.com {
    reverse_proxy 127.0.0.1:8794
}
```

nginx需要关闭请求缓冲并放宽读超时，因为设备端使用15到20秒的长轮询，请求体上限2MiB：

```nginx
location / {
    proxy_pass http://127.0.0.1:8794;
    proxy_http_version 1.1;
    proxy_request_buffering off;
    proxy_read_timeout 90s;
    client_max_body_size 3m;
}
```

只用Tailscale时可以不上公网：让中继绑定Tailscale地址，再用`tailscale serve`或私网证书提供HTTPS。

## 5. 增加设备

发放新设备身份，把条目加进`credentials`，然后重启中继。重启会改变epoch，已连接的设备自动重连；
重启窗口内结果未知的动作先按原ID查询。
