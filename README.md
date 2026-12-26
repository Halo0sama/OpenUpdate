# 开源更新 · OpenUpdate

Android 应用更新器。应用启动时扫描当前 Android 用户已安装的软件，查找小米应用商店和 Google Play 之外的更新。识别范围包括开源软件，以及有开发者下载渠道的其它应用。

- 根据 Android 记录的安装来源和两家商店的公开详情页排除商店应用。Google Play 检查美国和台湾的公开页面，账号、地区、设备兼容性或下架可能影响查询结果。商店渠道待核实的应用会暂停进入更新队列。
- 匹配 F-Droid、IzzyOnDroid、Obtainium 社区发布目录、Xposed 模块索引和已核实的开发者官网。项目发布支持 GitHub、GitLab 和 Codeberg。可在「设置 → 自定义来源」补充已安装应用的发布网址或 HTTPS APK 地址。
- 仓库索引使用固定的签名证书校验，缓存支持增量同步。部分 APK 可通过 HTTP Range 读取清单并比较实际版本号。完整下载后，安装前仍会核对包名、版本号和当前安装的签名，仓库文件另校验 SHA-256。需要完整下载后验签的候选标记为「待验签」。
- 应用列表在设备上匹配。查询公开商店时会发送已匹配到其它来源的单个包名。商店页面无需登录。

**Android 9+** · [下载 1.8.0 预览版](https://github.com/Halo0sama/OpenUpdate/releases/tag/v1.8.0) · [MIT 许可](LICENSE)

## 第一次使用

1. 从发布页下载 `OpenUpdate-1.8.0.apk`。安装后先等应用清单和来源索引加载完成。
2. 长按一个候选应用，检查识别出的项目地址、版本和发布时间。遇到同名分支时先核实来源。
3. 首次建议在设置中选择系统安装器，确认单个更新。已授权 Shizuku 时，自动模式可以直接安装通过校验的包。

应用需要查看已安装应用列表和请求安装软件包。请勿把真实应用清单、USB 配对信息或代理凭据附在公开反馈里。删除更新器不会卸载已经更新的应用。

## 自动发现项目

启用「项目发布目录」时，对尚未匹配且未忽略的第三方应用，在手机上读取基础 APK 中的代码和资源，按包名、应用名与 GitHub 仓库名或作者的相关性筛选。每次提取最多读取 64 MiB，本机应用自身的链接最多保留两个候选仓库。首次扫描较慢，后续复用本地提取结果，安装包更新后重新提取。

只向 GitHub 请求候选仓库的公开发布信息和 APK 片段，不上传本机 APK。仅当发布 APK 的清单包名相同且最低系统要求满足时才接受该来源。按实际版本号判断更新，继续执行商店排除和安装前验签。链接缺失、仓库只有预发布版或不支持分段读取时可能无法自动识别。

本地扫描包括与应用名称或包名对应的原生库。Xposed 目录同时解析项目网址与组织仓库名，按完整包名反查模块仓库。

### GitHub 包名反查

「设置 → GitHub 包名反查」默认关闭。开启后，常规扫描向 GitHub 搜索接口发送部分未匹配应用的包名，搜索仓库名和 README，必要时再用包名与应用名的共同关键词查仓库名。每轮最多 4 次搜索接口请求，常规搜索结果缓存 7 天，后续扫描继续处理。关闭「项目发布目录」会同时暂停反查。

CLI 支持显式指定单个包名或运行 `tools/openupdate --wait lookup all`。后者会把全部符合条件的未匹配包名分组发往 GitHub，每组最多 6 个包名，最多读取前 50 个搜索结果。显式查询非官方分支时，可能同时发送应用显示名并搜索分叉仓库。手机不会上传本地 APK。批量查询需要数分钟，不会自动安装。结果受 GitHub 限流、索引和排名影响。

反查开启时，若两个应用的包名前缀与本机签名均相同，更新器可用已识别项目作者和另一应用包名的末段推测仓库地址并向 GitHub 查询。更新器还会从已识别宿主 APK 提取插件发布链接，对插件按包名、设备变体和文件名匹配。跨平台项目最新发布属于其他平台时，会尝试读取最近标记为 Android 的稳定发布。反查结果需要匹配实际 APK 清单，在可读取签名块的情况下提前过滤证书明显不符的候选。远程证书片段不能证明 APK 完整性，安装前仍需完成文件验签。

## 内置命令行

通过已授权 ADB 调用 APK 内的 CLI。可查询未匹配应用、按包名反查、更新指定应用、检查队列和管理设置。详见 [CLI 命令参考](CLI.md)。

```sh
adb shell content call --uri content://io.github.opensourceupdater.cli --method help
adb shell content call --uri content://io.github.opensourceupdater.cli --method status
```

## 版本时间与忽略应用

长按应用可打开底部详情，查看已安装版本、最新版本和来源提供的发布时间。来源仅提供仓库收录时间或 APK 文件更新时间时，界面会按原义标注。

选择「忽略应用」会从识别结果和批量更新里隐藏该应用。设置中的「已忽略应用」可逐个恢复。

## 并行更新与暂停

批量更新会根据当前网络使用 1–4 路连接。多个应用可以同时下载，较大的 APK 在服务器支持时也可分段下载。下载完成并验签的 APK 会进入安装队列，安装与其它下载可以同时进行。

每个 APK 优先直连。可在「设置 → 下载线路」填写手机上的 HTTP 代理地址，或让应用使用系统代理或 VPN 作为备用线路。直连失败或持续约 8 秒低于 256 KB/s 时，下载会切换线路。支持 Range 且文件版本可确认时，切换后继续传输。

点「暂停更新」会停下本批下载和后续安装。已经提交给安装器的任务可以完成。点「继续更新」后，支持 Range 且文件版本可确认的服务器会从已下载位置接着传，其余下载会重新开始。暂停状态和临时文件由当前进程管理。

## 安装更新

默认在手机上安装。Shizuku 已启动并授权时，单项更新和一键更新会自动安装验签通过的 APK。Shizuku 不可用时，由系统安装器提示确认。「设置 → 安装方式」可选择安装方式并查看 Shizuku 授权状态。

Android 11 及以上可用 [Shizuku 的无线调试模式](https://shizuku.rikka.app/guide/setup/#start-via-wireless-debugging)在手机上配对和启动。配对只需一次，手机重启后需要重新启动 Shizuku。

批量更新期间复用已授权的 Shizuku 安装服务。系统安装器需要确认时，如果返回更新器却没有弹窗，点「重新打开确认」可重试同一安装会话，也可点「跳过此项」继续队列。

### 可选的 USB ADB 模式

通过数据线连接手机并授权 USB 调试。在电脑上运行：

```sh
python3 tools/usb-adb-install.py
```

保持终端运行，在手机的「设置 → 安装方式」选择「USB ADB」，再选择单项更新或一键更新。手机校验 APK，通过 USB 把文件传给电脑，由电脑执行 `adb install -r`。助手还会通过 HTTP 代理查询 Google Play 公开页面，默认代理是电脑上的 Clash `127.0.0.1:7897`。可用 `--store-proxy` 修改。按 Ctrl+C 会解除配对并移除临时转发。

电脑需要 `adb`、Python 3 和 SDK Build Tools 的 `aapt2`。连接多台 USB 设备时，可用 `--serial` 指定设备。手机也可通过系统安装器或 Shizuku 更新。无法直连 Google Play 时，可使用已配对的 USB 助手，或在手机端设置代理。

## 构建

使用 JDK 21、Android SDK 37、Build Tools 37.0.0、AGP 9.5.3 和 Gradle 9.9.3。最低支持 Android 9（API 28）。

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

发行版构建读取 `OPENUPDATE_KEYSTORE` 和 `OPENUPDATE_KEYSTORE_PASSWORD`。密钥别名为 `openupdate`，私钥密码与密钥库密码相同。发布后续版本时递增 `versionCode`，并使用同一个发行密钥覆盖安装。

```sh
./gradlew :app:assembleRelease :app:lintRelease
```

## 来源

- [Android 安装来源信息](https://developer.android.com/reference/android/content/pm/InstallSourceInfo)
- [F-Droid 索引接口](https://f-droid.org/docs/All_our_APIs/)
- [IzzyOnDroid 仓库和签名指纹](https://android.izzysoft.de/repo/info)
- [清华大学 F-Droid 镜像](https://mirrors.tuna.tsinghua.edu.cn/help/fdroid/)
- [Obtainium 社区发布目录](https://apps.obtainium.imranr.dev/)
- [Xposed 模块仓库](https://modules.lsposed.org/)及其[公开索引](https://github.com/rushiranpise/xposed-modules)
- [Shizuku API](https://github.com/RikkaApps/Shizuku-API)
