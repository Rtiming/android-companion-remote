# 构建应用

构建不用Gradle：`assemble.py`从模块清单合成源码、权限和随包资产，`build.sh`直接调用`kotlinc`、`r8/D8`、
`aapt2`、`zipalign`和`apksigner`。这样依赖面小、每一步可审查，代价是需要现成的工具链。

## 工具链

| 变量 | 说明 |
|---|---|
| `ANDROID_HOME` | Android SDK，需要`build-tools/36.0.0`与`platforms/android-36` |
| `ANDROID_STUDIO_APP` | Android Studio应用包（macOS布局），从中取`kotlinc`与`r8.jar` |
| `JAVA_HOME` | 可选，默认用Studio自带的JBR；JDK 21可用 |
| `RTIME_D8_JAR` | 可选，自定义`r8.jar`位置 |
| `RTIME_ANDROID_DEPENDENCIES` | 依赖缓存目录，默认`<输出目录>/dependencies` |
| `RTIME_ANDROID_SIGNING_DIR` | 签名目录，默认`<输出目录>/signing` |

Shizuku与AndroidX的AAR不会自动下载：按
`apps/rtime-mobile/modules/adapter/privilege-shizuku/android-dependencies.lock.json`里的URL取回文件，
放进依赖缓存目录，构建时逐个核对SHA-256。

## 构建

```sh
export ANDROID_HOME=/path/to/android/sdk
export ANDROID_STUDIO_APP="/Applications/Android Studio.app"
bash apps/rtime-mobile/android/build.sh "$PWD/out"
```

输出`out/rtime-mobile-admin-bridge.apk`。首次构建会在签名目录生成PKCS12密钥与随机口令：
请备份它，以后的更新必须用同一密钥签名，丢失后只能卸载重装。

构建前会先跑模块合同检查。只想验证内核与模块逻辑、不碰Android SDK时：

```sh
ANDROID_STUDIO_APP="/Applications/Android Studio.app" bash apps/rtime-mobile/tools/build.sh
```

## 发布与自更新

1. 把`modules/adapter/app-update/src/UpdatePolicy.kt`里的`BASE`改成自己的HTTPS发布目录，
   默认的`updates.example.invalid`不可用。
2. 构建并签名APK后用`apps/rtime-mobile/tools/release.py`生成`manifest.json`和按SHA-256命名的APK，
   原样上传到该目录。
3. 手机上用`rtime-phone update`或应用内“软件更新”检查、预览并安装。授予Shizuku后可走后台安装。

改应用ID时同时修改`admin-bridge/AndroidManifest.xml`的`package`与`UpdatePolicy.packages`。
