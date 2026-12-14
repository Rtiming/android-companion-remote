<!-- SPDX-License-Identifier: AGPL-3.0-only -->

# file.transfer

管理用户明确选取、分享或接收的普通文件，仅远控应用装配。纯策略定义大小、分段和名称边界；
Android组合层负责SAF、私有队列、HTTPS和MediaStore；中继负责同设备绑定、持久化与完整性校验。
没有跨应用私有目录、任意URI下载或shell入口，不依赖Shizuku。安全边界见`docs/security-model.md`。
