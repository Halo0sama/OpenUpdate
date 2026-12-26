# 开源更新内置 CLI

从 1.7.0 开始，命令入口在 APK 内。用已授权的 ADB 调用当前用户的更新器即可。无需启动安装助手，也不需要电脑上的 Python。普通应用不能调用此接口。它只接受 Android shell 或 root UID，不监听网络端口。

```sh
adb shell content call --uri content://io.github.opensourceupdater.cli --method help
adb shell content call --uri content://io.github.opensourceupdater.cli --method scan
adb shell content call --uri content://io.github.opensourceupdater.cli --method status
adb shell content call --uri content://io.github.opensourceupdater.cli --method list --arg updates
adb shell content call --uri content://io.github.opensourceupdater.cli --method info --arg moe.ouom.neriplayer
```

命令名放在 `--method`，参数作为一个字符串放在 `--arg`。返回值在 Android Bundle 的 `json` 字段里。接口版本为 `api=1`。命令失败会返回 `ok=false` 和 `error`，不能只看 adb 进程退出码。扫描和更新均为异步操作，`ok=true` 表示命令已接受。扫描结束后检查 `problems`，更新结束后检查 `failed` 与 `succeeded`。查询结果可能包含包名和自定义来源链接，请勿公开完整日志。

## 命令

| 命令 | 参数 | 作用 |
|---|---|---|
| help | 无 | 查看命令 |
| status | 无 | 查看状态、下载字节、网速、队列、当前安装会话、成功包名和失败原因 |
| scan | 无 | 扫描本机并同步目录 |
| list | all、updates 或 unmatched | 默认列出已识别应用。updates 仅列可更新项。unmatched 列出没有匹配来源且未忽略的非系统、非商店管理应用，未必开源 |
| info | 包名 | 查看已识别应用的版本、签名、项目和候选 APK |
| lookup | 未匹配包名 | 向 GitHub 搜索该包名，必要时尝试包名末段。对非官方分支还可能搜索显示名。重新扫描后用 info 核对。需开启项目发布目录，不会开启自动反查 |
| lookup | all | 1.8.0 起，显式向 GitHub 分组查询全部符合条件的未匹配包名，非官方分支还可能发送显示名。需开启项目发布目录和包名反查 |
| update | 包名、英文逗号分隔的包名或 all | 更新选择的应用。任一包名无效则整条命令拒绝执行 |
| retry | 无 | 按本进程最近一批的失败包名重试，需要这些应用仍有更新 |
| pause、resume | 无 | 暂停、恢复当前批次。已提交的安装可以完成 |
| cancel | 无 | 取消排队、下载和未提交的任务，不撤销已提交的安装 |
| confirm | 无 | 在前台更新器重新打开当前系统确认页。不会代替用户同意安装 |
| skip | 无 | 跳过当前等待系统确认的安装 |
| ignored、ignore、restore | 列表无需参数，其他传包名 | 查看忽略列表、忽略或恢复应用 |
| sources、bind、unbind | 列表无需参数，绑定传 包名=HTTPS地址，移除传包名 | 管理自定义来源，绑定和移除后重新扫描 |
| settings | 无 | 查看版本、安装方式、权限、代理和反查设置，不返回配对令牌 |
| set | github=true 或 false | 启停项目发布目录 |
| set | packageSearch=true 或 false | 启停自动向 GitHub 发送候选包名和关键词，默认关闭 |
| set | installMode=AUTO、SYSTEM 或 USB | 选择自动、系统安装器或已配对 USB 助手 |
| set | proxy=主机:端口 或 proxy=off | 设置代理或关闭显式代理 |

扫描期间 list 和 info 可能仍是上一轮结果。首次调用或手机回收进程后，先 scan，再等 status 的 scanning 变为 false。批次状态和队列在进程内保存。需要长时间执行时可先运行以下命令使更新器保持前台。安装确认仍由 Android 处理。

```sh
adb shell am start -n io.github.opensourceupdater/.MainActivity
```

## 批量反查

确认愿意将未匹配包名发给 GitHub 后再执行。常规扫描有 4 次搜索上限，显式批量反查会分组轮询，每组间隔约 7 秒，遇到搜索限流会保留已取得的结果并在 problems 中报告进度。列表不包含系统应用、商店管理应用和已忽略应用，命令只检查来源，未执行安装。

```sh
tools/openupdate --wait set packageSearch=true
tools/openupdate list unmatched
tools/openupdate --timeout 900 --wait lookup all
tools/openupdate list updates
```

没有电脑端脚本时直接调用 APK，并用 status 观察进度。

```sh
adb shell content call --uri content://io.github.opensourceupdater.cli --method lookup --arg all
```

## 可选电脑端快捷命令

项目内的 tools/openupdate 使用 Python 3.8+ 和 adb 解析返回的 JSON。支持 -s 选择设备。以下命令按需分别执行，update 会实际安装。

```sh
tools/openupdate --wait scan
tools/openupdate list updates
tools/openupdate list unmatched
tools/openupdate --wait lookup org.example.reader
tools/openupdate --wait update org.example.reader,org.example.notes
tools/openupdate --wait update all
tools/openupdate status
tools/openupdate --wait retry
```

加 --wait 会轮询至空闲、暂停或等待系统确认。默认等待 600 秒，可用 --timeout 修改。退出码 0 表示命令已接受或等待完成，1 表示调用失败，2 表示暂停或等待确认，3 表示批次有失败项，4 表示扫描失败，124 表示等待超时。超时不会取消手机上的任务。部分来源不可用时仍可完成扫描，需检查 problems。
