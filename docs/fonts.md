# 字体与本地打包

本文面向本机构建与字体维护；日常设置见[使用指南](usage.md#字体字重)。

## 本机 Apple Music 发行包

登录、授权和 sample 解密由隔离进程内的 Kotlin Hiro 实现提供，不再需要私有认证运行库、客户端 JSON 或随包证书。Debug 和 Release 均要求显式传入 `-PprivateAppleMemoryJniDir`；该目录只能包含纯共享缓冲运输库 `libfantastic_apple_memory.so`，必须至少有 `arm64-v8a`。缺少运输层时构建停止，不退回 Binder 大数组或明文临时文件。

用 Android NDK 26.3.11579264 从项目源码生成该库，再构建：

```sh
python tools/build_apple_memory.py --ndk "$ANDROID_NDK_HOME" --output .work/apple-memory-jni
gradle :app:assembleDebug -PprivateAppleMemoryJniDir=.work/apple-memory-jni
```

APK 交付核对该目录的每个 ABI 与最终包逐字节一致；运输层没有 Apple 登录、签名、FairPlay 或媒体解密代码。Hiro/Kotone 的固定源版本和许可见 `app/src/main/assets/licenses/hiro-source.json`。字体打包规则不变。


## 项目字体打包

24 个已核验字体文件直接保存在受 Git 跟踪的 `app/src/main/assets/am-fonts/`，Release、Debug 和公开构建均从该目录打包，不再依赖 `.work/local-am-fonts`、本机 junction 或 `includeLocalAmFonts` 参数。必需字体为 `sf_pro_android_ui.ttf`、`sf_pro_rounded_android_ui.ttf`、`hiragino_sans.ttc` 和 `apple_sd_gothic_neo.ttc`；缺失时构建停止。文件大小、SHA-256 和字体内嵌版权／许可字段记录于同目录 `manifest.json`，许可边界见 `app/src/main/assets/licenses/bundled-fonts.txt`。字体资产按已核验版本恢复，不声称重新从第一方下载。

按 [Apple 的 CJK 字体建议](https://support.apple.com/zh-cn/guide/pages/tanfbd4156e/mac)，Android 10 及以上的界面和歌词共用 SF Pro 与 CJK 回退链：简体中文用苹方-简、台湾繁体用苹方-繁、香港和澳门用苹方-港，日文用无衬线 Hiragino Sans，韩文用 Apple SD Gothic Neo。应用语言决定汉字字形与回退顺序；苹方 UI 使用自身的 `wght`（100–900）和固定 `wdth=100`，不传 SF 的 `opsz`。请求字重优先，并补齐真实 400/700 实例供常规/粗体 run 选择；日文和韩文保留完整静态字重家族。Android 8–9 的 CJK 继续使用系统字体。

苹方固定为 [ACT-02/PingFangUI-VF 21.4d1e1](https://github.com/ACT-02/PingFangUI-VF/releases/tag/21.4d1e1)原始附件 `PingFangUI.tahoe.26.4.1.wght.wdth.ttc`，70,100,384 bytes（66.85 MiB），SHA-256 为 `d1705d6a5e8e4c5981ec39ffd12effb7854c8bd4c20b5dba7e2db922f558e7c7`。手机保留原始集合，使用 SC0／TC1／HK2，澳门使用 HK；MO3／JA4 不启用，不在手机上裁剪或重建集合。原先移除 MO 的本地文件不是同一身份，不能作为同版原始文件导入。来源说明沿用[固定版本 README](https://raw.githubusercontent.com/ACT-02/PingFangUI-VF/8a901f9d8820bf8752fa20ca9903a33c9f225bbc/README.md)；项目 AGPL-3.0-only 不替代字体使用条件。SF 的公开下载也不等于开源或新增分发授权。

苹方仍只在运行时下载，不进入项目字体目录或 APK。资产合并排除 `pingfang_ui_vf.ttc` 及旧名 `pingfang_ui.ttc`、`pingfang.ttc`。其余 TTF／TTC 保持不压缩及只读映射，源 Font 数据复用、128 项 Typeface 和 32 项 CJK LRU 缓存策略不变。字体进入版本控制不改变其版权；项目 AGPL-3.0-only 不向第三方字体授予分发许可。

## 苹方下载与管理

进入「设置 → 外观与歌词 → 苹方字体下载与管理」，入口在字重滑块上方。首次启动不自动下载；未下载或停用时，SF 等内置字体继续使用，非日／韩地区的 CJK 文字暂用系统回退，避免误选日文字形。启用苹方前先完成原始 TTC 的大小、SHA-256 和字体构建校验。Android 8–9 的自定义 CJK 路径不支持此功能，不推荐下载无效字体。

- 自动线路为 GitHub 直连 → `gh-proxy.com` → `ghfast.top`；仅直连不使用代理，加速模式只走两条固定代理。`gh-proxy.org` 仅是同服务的手动备用，不算独立容灾方。第一次允许公共代理前须确认 IP 和公开资源路径可见的隐私说明；不发送账号、Cookie 或 Token。
- 默认仅非计费网络；确认下载或继续时可单次放行计费网络。换线可能从头下载，已传输后的计费网络切线需再次确认。不跨通道拼接数据，不关闭 TLS，不接受代理自报的新哈希。
- 离开设置仍在前台下载，后台暂停，回前台只恢复非用户暂停且网络允许的任务。进程退出后保留进度，下次启动需手动继续；不借用播放服务、常驻字体服务或唤醒锁。
- 同一文件、通道及服务器校验标识才续传。完整 `200` 重建临时文件，错位 `206` 拒绝写入，`416` 最多从头重取一次，限流尊重 `Retry-After`。校验或更新失败保留已安装版本，不循环重试。
- 下载文件放在 `noBackupFilesDir/fonts/`，不占歌曲缓存、不进入 Android 备份。文件按哈希不可变存放，索引原子提交；仅在真正启用时发布字体代次。界面和歌词热更新不重载歌曲、歌词或播放时钟，歌词手势期间延后应用。
- 可暂停、继续、取消、删除及通过系统文件选择器导入同版原始 TTC；同名不同版不能绕过校验。已映射文件先停用后清理，当前进程无法安全释放的占用显示为待清理，下次进程启动回收，不承诺立即释放空间。

公开构建没有本地 SF 时，用户启用苹方后使用苹方主字族和系统缺字回退，因此苹方覆盖的 Latin 也可能随之变化；存在本地 SF 的构建仍以 SF 为主字族。停用苹方不改变 SF／其他语种资产或字重。

## 可信清单维护

`app/src/main/assets/fonts/` 仅保存苹方清单、固定 RSA 公钥和分离签名，不保存字体。检查更新读取项目 `main` 的相同路径，只接受原始字节签名有效、schema 兼容及版本不回退的目录；更新失败保留最近可信清单。任务分支合入前远端目录尚不可用，不影响内置首发目录。维护者更新身份或来源后须递增目录版本，用原私钥运行 `python tools/sign_font_catalog.py --catalog app/src/main/assets/fonts/catalog.json --key /private/font-catalog.pem` 签署；该维护命令依赖 Python `cryptography`，应用与构建不依赖它。私钥只放忽略目录或安全存储，不能入库；丢失密钥须通过应用版本更换信任根。


## 字重映射与布局

正文、标题和歌词的自定义字重范围为 100–900，按整数保存；拖动时只更新设置页数值，松手后才保存并应用字体，避免沿途每个字重都重建字体与布局。未设置或恢复默认时沿用各处既有样式，不改变字号、行高或字宽轴。操作入口见[使用指南](usage.md#字体字重)。

- 正文：正文/标签、列表文字、说明和播放器艺人等；标题：页面/分区/卡片标题及播放器曲名。显式加粗或中黑的标题也服从标题设置，不被固定的 `FontWeight` 覆盖。
- 歌词：主词、伴唱、译文和音译共用该值；修改时重建文本布局，但不重新加载歌词、不重置播放时钟。创作者署名与来源说明保留原有常规/粗体区分。
- 默认仍使用原有 `500→510`、`600→590`、`900→1000` 映射；自定义值按原值请求 SF 和苹方 VF，不再套用该映射。苹方的地区与字重缓存继续共享同一只读 TTC 映射；日文、韩文和系统字体按实际可用字重匹配，旧系统不保证连续字重显示。字体自然字宽或轮廓变化可能影响折行，不用改字号或压扁文字掩盖。
