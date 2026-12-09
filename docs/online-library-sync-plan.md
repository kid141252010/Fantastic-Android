# 在线资料库同步与迁移方案

## 结论

把资料库拆成三个层次：

1. **平台在线资料库**：Apple Music、QQ 音乐、网易云音乐账号中的真实歌单、收藏、艺人、专辑和歌曲。
2. **App 在线镜像**：按账号和同步范围缓存在线资料库，供离线浏览与搜索。
3. **本地资料库**：用户在 App 内创建的本地歌单、文件夹和未写回平台的条目。

平台在线资料库是在线数据的事实来源。App 不把在线镜像伪装成本地歌单，也不因屏蔽规则删除平台数据。所有云端写入都由用户在前台明确触发，并在可行时重新读取平台结果确认。

## 当前代码事实

当前 `MusicLibrary` 是离线优先的单文件资料库，存储：

- `LibraryEntry`：歌曲、专辑、艺人、歌单和音乐视频。
- `LibraryPlaylist`：本地歌单及其歌曲顺序。
- `LibraryFolder`：本地歌单文件夹。
- `music-library.json`：使用 `AtomicFile` 持久化。

当前平台账号适配器只暴露少量能力：

- `ProviderAccountClient` 有推荐、读取单个歌单歌曲和音频取址。
- QQ 和网易云当前没有统一的“读取账号资料库”或“写入资料库”接口。
- Apple 目录客户端已有账号授权请求，但当前路由策略主要覆盖目录、推荐和搜索，不包含完整的 `/v1/me/library/*` 读写矩阵。
- `Track` 的统一模型没有覆盖所有平台写入所需的原生歌曲类型、库内 ID 和歌单 occurrence ID。

因此，这不是给 `MusicLibrary.add()` 加开关，而是新增按账号隔离的在线资料库模块。

## 目标数据模型

### 账号分区

每份在线缓存和同步策略都必须绑定账号分区：

```text
OnlineAccountKey
  provider: Apple | QQ | Netease
  accountId: provider account identity
  accountGeneration: session generation
  storefront: Apple only, when applicable
```

账号切换、退出登录或登录会话失效时：

- 停止该账号的请求和写入队列。
- 丢弃未完成请求的结果。
- 不读取旧账号的推荐、在线资料库或写入目标。
- 保留本地资料库；本地条目不因退出账号消失。

账号凭据继续留在现有加密会话存储中。在线资料库缓存只保存必要的非秘密元数据，不保存 Cookie、Music User Token、短信验证码或完整请求体。

### 在线资源

```text
OnlineResource
  account: OnlineAccountKey
  kind: Song | Album | Artist | Playlist
  remoteId: provider-native ID
  catalogId: optional catalog ID used for cross-resource requests
  title / artist / album / artwork / duration
  remoteUpdatedAt: optional provider timestamp
  observedAt: local observation time
  state: Present | Removed | Incomplete
```

在线歌曲必须同时保存：

- 平台原生歌曲 ID。
- 可用于添加资料库或歌单的目录 ID，若平台提供。
- 账号分区。
- 原始平台类型和必要的写入类型。

不能只用统一的 `Track.id`推断写入字段。QQ歌曲写入还需要平台返回的歌曲类型；Apple库内资源 ID 与目录 ID 也可能不同。

### 在线歌单歌曲 occurrence

平台歌单可能出现重复歌曲。在线镜像不能用 `source + songId` 直接去重，否则会丢失重复项和顺序。每个歌单歌曲位置保存：

```text
OnlinePlaylistOccurrence
  playlistKey
  occurrenceId: provider entry ID, or stable fallback from remote position
  songKey
  position
  addedAt: optional
```

只有在平台明确返回完整列表后，才把本次未出现的旧 occurrence 标记为移除。分页中断、登录失效、单页失败和响应不完整都不能触发删除。

## 同步范围

同步策略按平台独立保存。用户可以让 Apple、QQ、网易云使用不同范围。

### 范围类型

| 范围 | 含义 | 后续同步行为 |
| --- | --- | --- |
| 平台全部 | 读取该平台账号可读取的全部资料库类别 | 继续刷新全部已支持类别 |
| 指定歌单 | 读取用户选择的在线歌单及其歌曲 | 只刷新这些歌单及其歌曲 |
| 指定艺人 | 读取用户选择的艺人和该范围内的资源 | 只纳入匹配艺人的歌曲、专辑和歌单内容 |
| 指定专辑 | 读取选择的专辑及曲目 | 只刷新这些专辑和曲目 |
| 指定歌曲 | 读取选择的歌曲 | 只刷新这些歌曲 |
| 收藏／喜爱 | 读取平台提供的喜爱歌曲或收藏资源 | 继续刷新对应的喜爱资源 |
| 关闭平台 | 不读、不显示在线镜像 | 不影响该平台远端数据和本地资料库 |

“置顶歌手”不直接等同于“平台关注歌手”。适配器应先读取平台明确提供的关注、收藏或库内艺人列表；如果平台没有置顶概念，界面显示为“选择艺人”，保存平台原生 ID，不依据名称猜测身份。

### 范围选择器

首次同步向导按以下顺序执行：

1. 选择平台。
2. 选择类别：全部、歌单、艺人、专辑、歌曲、收藏／喜爱。
3. 展开分页结果，用户勾选具体项目。
4. 显示预计项目数量和平台当前登录账号。
5. 用户确认后开始只读同步。

每个平台都要显示独立的状态：未配置、等待登录、同步中、部分成功、已完成、需要重新登录和失败。一个平台失败不能回滚另外两个平台已完成的镜像。

### 屏蔽规则

屏蔽规则是本地同步过滤器，不是平台删除操作。规则按账号保存：

```text
LibraryBlockRule
  account
  kind: Artist | Playlist | Album | Song
  remoteId
  enabled
  updatedAt
```

默认匹配语义：

- 屏蔽艺人：屏蔽该艺人的歌曲和专辑，无论歌曲来自哪个已选歌单。
- 屏蔽专辑：屏蔽该专辑的歌曲。
- 屏蔽歌曲：屏蔽该歌曲的所有出现位置。
- 屏蔽歌单：隐藏该歌单，并屏蔽仅通过该歌单进入镜像的歌曲；同一歌曲若还来自其他已选范围，仍可保留。
- 屏蔽规则优先于包含范围。
- 屏蔽只影响 App 展示、搜索、播放队列和自动同步，不删除远端资源。

如果用户要从平台移除歌曲或退出歌单，应使用明确的“平台操作”入口，而不是“屏蔽”。

### 持续同步

当前没有证据表明三平台都提供可直接依赖的推送或增量变更流。因此第一版采用“近实时刷新”，不承诺真正的服务器推送：

- 登录成功后首次同步。
- App 回到前台时，在冷却时间后刷新已选范围。
- 用户点击“立即同步”时刷新。
- App 内完成云端写入后重新读取受影响资源。
- 后台只做受系统调度限制的低频只读刷新；不在后台自动写入云端。

每次同步保存：

```text
SyncState
  account
  policyRevision
  lastStartedAt
  lastCompletedAt
  cursorByResource
  remoteSnapshotHash
  result: Complete | Partial | Failed
  errorClass: Login | Network | Http | Protocol | Incomplete
```

Apple 使用官方 `next` 分页链接。QQ 和网易云只有在适配器取得可靠的分页或总数证据后才能增量同步；无法确认完整性的接口必须返回 `Incomplete`，不能静默覆盖旧镜像。

## 三平台能力规划

### Apple Music

官方 Apple Music API 已公开以下能力：

- 读取 `/v1/me/library/songs`、`albums`、`artists`、`playlists`。
- 添加目录资源到用户 iCloud Music Library。
- 添加资源到喜爱资源。
- 创建在线资料库歌单。
- 向在线资料库歌单添加歌曲。

实现上需要：

1. 扩展 Apple 路由白名单和请求分类，允许安全的 `/v1/me/library` 资源路径。
2. 为分页、资源类型、`ids[...]` 参数和 JSON 写入体建立独立的请求构造器。
3. 读取库内对象时保留库内 ID 和目录 `playParams` 信息。
4. 对添加、收藏、建歌单和加歌单分别处理 202、201、204 等成功状态。
5. 写入成功后重新读取受影响资源，不能仅凭 HTTP 成功就更新本地镜像。
6. 账号 token 失效时终止该账号队列，并沿用现有账号失效处理。

Apple 的“加入资料库”和“加入喜爱”可以直接提供按钮，不需要询问目标。歌曲菜单应分别保留两个动作，避免把“喜爱”误解成普通本地收藏。

### QQ 音乐

当前 App 的 QQ 适配器已经能读取指定歌单歌曲，但没有账号资料库同步和写入接口。公开的 QQMusicApi 参考实现显示出以下可调查能力：

- 获取用户创建歌单。
- 获取用户关注歌手。
- 读取“我喜欢”歌单，公开参考实现使用固定目录 ID 201。
- 创建歌单。
- 将歌曲加入歌单或“我喜欢”。

这些是私有协议兼容参考，不是当前 App 已实现的契约。接入前必须在 `QqAccountClient` 中用当前登录会话验证响应结构、分页、歌曲类型、写入返回码和账号归属。不能直接复制第三方实现的请求签名、凭证字段或限制。

### 网易云音乐

当前 App 已能读取指定歌单和歌曲详情，但没有账号资料库同步和写入接口。网易云适配器需要补齐：

- 用户歌单和喜爱歌曲的读取。
- 关注艺人或平台可读取的收藏范围。
- 歌单创建。
- 添加歌曲到指定歌单或喜爱歌单。
- 写入后的重新读取确认。

网易云现有登录会话由加密账号存储提供。新资料库模块只能调用已登录会话，不能把 Cookie 暴露给 `MusicLibrary`、导出文件或诊断日志。具体接口和参数以当前适配器的实际协议响应为准；未完成验证前，界面应标记为“平台写入能力暂不可用”，不能显示成功按钮。

## 本地资料库迁移

迁移必须先生成一次本地快照备份，再执行任何替换或云端写入。备份进入 App 私有目录，带迁移时间、来源版本和校验值；不上传平台，也不进入资料库导出。

### 选项一：保留旧本地资料库

- 旧本地歌曲、歌单和文件夹全部保留。
- 在线镜像以“在线”来源展示。
- 同一平台同一资源在展示层合并为一条，但保留本地收藏时间、本地歌单关系和在线账号关系。
- 本地歌单不自动变成在线歌单。
- 不向平台写入任何旧本地歌曲。

这是默认且风险最低的迁移方式。

### 选项二：用在线资料库替换本地资料库

- 先保存本地迁移备份。
- 清除本地资料库的展示层内容，不删除已下载文件和播放缓存。
- 只显示同步范围内的在线镜像。
- 本地未写回平台的歌单和文件夹不再显示，但可从迁移备份恢复。
- 在线平台数据不做删除、重命名或覆盖。

替换是本地破坏性操作，必须在确认页明确列出将隐藏的本地项目数量，并要求再次确认。

### 选项三：合并本地与在线资料库

- 保留本地项目。
- 添加在线镜像。
- 使用 `provider + account + kind + remoteId` 去重在线资源。
- 不按歌名、艺人名或专辑名自动合并不同平台资源。
- 同名本地歌单与在线歌单分开显示，不按名称猜测同一歌单。
- 本地歌曲可作为“待写回平台”列表，等待用户选择目标平台和目标歌单。

合并不会默认把本地歌曲上传平台。云端写回是迁移向导中的独立步骤。

## 本地歌曲写回平台

只有用户选择“合并并写回”时才执行。每个平台单独确认，部分失败不回滚其他平台。

### 写回目标

对每个平台显示两个选项：

1. **加入喜爱歌单／喜爱资源**。
2. **新建在线歌单后加入**：输入歌单名称，默认名称为“Fantastic 导入 YYYY-MM-DD”。

第一版不自动选择远端已有同名歌单，不按名称覆盖，也不删除远端歌单。后续可以增加“选择已有歌单”，但仍必须按远端 ID 保存映射。

### 写回前检查

每首待写回歌曲必须满足：

- 来源平台与目标平台一致。
- 有平台原生歌曲 ID。
- 有目标账号的有效登录会话。
- 已取得平台要求的歌曲类型、目录 ID或库内 ID。
- 未命中该账号的屏蔽规则。

无法安全映射的歌曲进入“无法写回”列表，不根据歌名自动搜索替换。用户可以在列表中查看失败原因并单独处理。

### 写回执行

```text
用户确认
  -> 固定账号分区
  -> 读取目标歌单／创建目标歌单
  -> 分批写入歌曲
  -> 重新读取歌单或喜爱资源
  -> 更新在线镜像
  -> 保留逐项成功、跳过、失败结果
```

网络超时发生在“创建歌单”之后时，不能盲目重试创建。应先重读用户歌单，结合本次迁移的本地操作记录和远端 ID，由用户确认恢复。写入操作记录不保存凭据。

## 歌曲菜单行为

### Apple Music

显示：

- 加入资料库。
- 加入喜爱。
- 加入本地歌单。

“加入资料库”和“加入喜爱”直接执行对应平台操作，完成后重新读取该资源。平台拒绝、账号失效和网络失败分别显示，不把本地收藏成功冒充平台成功。

### QQ 音乐与网易云音乐

显示：

- 加入本地歌单。
- 加入平台资料库……

点击“加入平台资料库……”后弹窗询问：

- 加入喜爱歌单。
- 新建在线歌单并加入。
- 取消。

默认每次询问，不把一次选择静默应用到其他平台或其他账号。若用户开启“记住此平台选择”，也只能保存为该平台、该账号的偏好，并提供设置入口清除。

如果用户未登录：

- “加入本地歌单”继续可用。
- 云端选项进入对应平台登录入口。
- 不创建本地假记录来表示云端已成功。

## 模块与接口建议

### `OnlineLibraryStore`

职责：按账号持久化在线资源、歌单 occurrence、同步状态和迁移映射。只处理原子存储、账号分区和快照，不知道平台请求细节。

### `ProviderLibraryAdapter`

职责：隐藏平台差异，提供小而深的接口：

```text
read(scope, account) -> OnlineLibraryReadResult
createPlaylist(name, account) -> RemotePlaylist
addTracks(target, tracks, account) -> WriteBatchResult
addFavorites(tracks, account) -> WriteBatchResult
refresh(resourceKeys, account) -> OnlineLibraryReadResult
```

Adapter 内部负责分页、协议解析、速率限制、账号代际检查和平台错误归类。QQ、网易云和 Apple 各自实现 Adapter；不能把三平台的请求参数摊给 UI。

### `LibrarySyncCoordinator`

职责：

- 读取 `SyncPolicy`。
- 调用 Adapter。
- 写入 `OnlineLibraryStore`。
- 应用屏蔽规则。
- 生成本地展示投影。
- 暴露每个平台的进度和错误。
- 在账号切换时取消旧任务。

### `LibraryMigrationCoordinator`

职责：

- 创建本地备份。
- 执行保留、替换或合并。
- 生成待写回列表。
- 逐平台执行用户确认过的云端写回。
- 保存远端歌单映射和逐项结果。

### UI 入口

建议拆成三个入口：

- `设置 → 资料库 → 在线资料库同步`：首次同步、范围、屏蔽、刷新频率和账号状态。
- `资料库 → 在线资料库`：按平台查看在线镜像和同步状态。
- `资料库 → 迁移本地资料库`：保留、替换、合并和写回向导。

现有本地资料库页面继续支持本地歌单和文件夹。在线歌单显示平台标记、账号显示名和同步时间；本地歌单不显示虚假的平台分享链接。

## 分阶段交付

### 阶段一：只读基础和数据隔离

- 新增账号分区、在线资源、occurrence、范围策略和屏蔽规则模型。
- 建立 `OnlineLibraryStore`。
- Apple 先接入歌曲、专辑、艺人、歌单只读分页。
- QQ、网易云先接入已验证的用户歌单读取。
- UI 显示在线镜像，不改变本地资料库行为。

验收重点：账号切换隔离、分页完整性、重复歌曲顺序、部分失败不删除旧数据。

### 阶段二：范围、屏蔽和持续刷新

- 完成首次同步向导。
- 完成按平台独立范围。
- 完成艺人、歌单、专辑、歌曲屏蔽。
- 增加前台刷新、手动刷新和同步状态。
- 只对完整读结果执行远端删除标记。

验收重点：一首歌曲从多个歌单进入时的筛选语义，以及屏蔽后恢复范围的行为。

### 阶段三：本地迁移

- 增加迁移前备份。
- 实现保留、替换、合并。
- 让在线镜像与本地歌单在 UI 和搜索中有明确来源。
- 保留旧导入导出格式的读取能力。

验收重点：替换后恢复备份、合并去重、同名歌单不误合并、下载文件不被删除。

### 阶段四：云端写回和歌曲菜单

- Apple 加入资料库、加入喜爱、建歌单和批量加歌单。
- QQ、网易云完成私有协议适配和账号归属验证后，再开放写入按钮。
- 加入逐项结果、重读确认和失败恢复。
- 接入歌曲菜单的三平台差异行为。

验收重点：重复点击不产生错误重复歌单；超时恢复不盲目重复创建；云端成功与本地成功分开显示。

## 风险与必须保留的边界

| 风险 | 处理 |
| --- | --- |
| 私有平台接口变化 | Adapter 隔离协议；未验证能力不显示成功操作 |
| 账号切换污染 | 所有请求、缓存、队列和映射绑定账号代际 |
| 分页不完整导致误删 | 只有完整读取才允许标记远端移除 |
| 同名歌曲或歌单误合并 | 只用平台 ID；名称仅用于展示 |
| 云端写入重复 | 创建后先重读；超时不盲重试 |
| 用户误以为屏蔽会删除平台数据 | UI 明确写“仅影响 App 同步，不删除平台内容” |
| 本地替换造成数据丢失 | 替换前强制备份，并提供恢复入口 |
| 导出泄露账号资料 | 导出不包含 token、Cookie、账号会话和原始请求体 |
| 后台意外修改云端 | 后台只读；所有写入需要前台明确操作 |

## 待产品确认的四个决策

1. **默认迁移方式**：建议默认“保留旧本地资料库并合并展示”，不执行破坏性替换。
2. **范围默认值**：建议首次同步默认“选择范围”，不直接读取三平台全部资料库；用户主动选择“全部”。
3. **持续刷新频率**：建议前台回到应用时刷新，采用平台级冷却时间；第一版不承诺后台实时推送。
4. **本地歌曲写回**：建议默认关闭。用户在迁移向导中逐平台确认“喜爱”或“新建在线歌单”，不自动上传。

## 能力证据

- Apple 官方资料库读取：
  - [Get All Library Songs](https://developer.apple.com/documentation/applemusicapi/get-all-library-songs)
  - [Get All Library Albums](https://developer.apple.com/documentation/applemusicapi/get-all-library-albums)
  - [Get All Library Artists](https://developer.apple.com/documentation/applemusicapi/get-all-library-artists)
  - [Get All Library Playlists](https://developer.apple.com/documentation/applemusicapi/get-all-library-playlists)
- Apple 官方资料库写入：
  - [Add a Resource to a Library](https://developer.apple.com/documentation/applemusicapi/add-a-resource-to-a-library)
  - [Add Resource to Favorites](https://developer.apple.com/documentation/applemusicapi/add-resource-to-favorites)
  - [Create a New Library Playlist](https://developer.apple.com/documentation/applemusicapi/create-a-new-library-playlist)
  - [Add Tracks to a Library Playlist](https://developer.apple.com/documentation/applemusicapi/add-tracks-to-a-library-playlist)
- QQ 私有协议兼容参考：
  - [QQMusicApi user module](https://l-1124.github.io/QQMusicApi/reference/modules/user/)，固定参考提交 `e1a367d0b0cc8db5882df5efa4392668631e1fee`。
  - [QQMusicApi songlist module](https://l-1124.github.io/QQMusicApi/reference/modules/songlist/)，固定参考提交 `e1a367d0b0cc8db5882df5efa4392668631e1fee`。
- 网易云私有协议兼容参考：
  - [NCM API Rust SDK](https://github.com/SPlayer-Dev/ncm-api-rs)，固定参考提交 `133b65bfe482e41ebccf018870d3fce07bf58eb3`。

上述 QQ 和网易云资料只证明存在可调查的兼容实现。它们不证明当前 App 已具备这些能力，也不能替代当前登录会话下的验证。
