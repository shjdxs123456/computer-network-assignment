# 手机端对接说明（给手机端同学）

> 本文只讲一件事：**手机 App 该怎么跟电脑通信**。手机端不用理解电脑怎么做决策，
> 只需要做三件事：**连上电脑、如实上报"我在播什么"、收到指令就执行暂停**。
> 完整协议规格见 [../computer/net/protocol.md](../computer/net/protocol.md)，本文是它的"手机视角精简版 + 可照抄的字段表"。

---

## 0. 分工一句话

| 角色 | 职责 |
| --- | --- |
| 电脑（TCP 服务端） | 监听 8765 端口，做决策，下发"该谁播 / 暂停谁" |
| 手机（TCP 客户端） | 主动连电脑，上报播放状态，收到暂停指令就暂停对应 App |

手机是"被指挥的一方"：只上报、只执行，不参与决策。其中"读播放状态"和"暂停 App"在现代 Android 上要借助 **Shizuku** 获得 shell 权限来做（见第 7 节），网络通信部分不受影响。

---

## 1. 连接方式

- **传输**：TCP。手机主动连电脑，电脑不主动找手机。
- **地址**：手机里填电脑的 IPv4 地址（形如 `192.168.1.23` 或热点网段的 `192.168.43.x`）。
- **端口**：`8765`（写死在电脑配置里，通常不用改）。
- **配对码**：6 位数字（默认 `123456`，电脑启动时打印在屏幕上）。手机连上后第一条消息必须带上它，错了会被直接断开。
- **协议版本**：`1`，写死。版本不一致也会被断开。
- **连接超时**：TCP connect 超时 5 秒，连不上要能重试。

### 1.1 校园网有 AP 隔离，必须用「手机开热点」

学校 WiFi 普遍开了 **AP 隔离**：同一 WiFi 下的设备能上网，但彼此连不通，
手机和电脑在校园网里**无法直连**。所以实际使用走**手机开热点**，步骤：

1. 手机先开「个人热点」，电脑的 WiFi 连上这个热点。
2. 电脑端程序**启动时**会打印一排 IP（推荐 IP + 本机所有 IP），
   手机端填「电脑连上热点后新出现的那个 IP」，通常是 `192.168.43.x` 这类热点网段。
3. 手机 App 的 IP 输入框必须**可改、可保存**——换网络 / 换热点后 IP 会变。

> 电脑启动时会打印：`本机所有 IP`、`端口`、`配对码`。手机 App 要能让用户
> **手动填 IP 和配对码，填一次就记住**，并且 IP 一定要可改。

### 1.2 自动发现 IP（UDP 广播，填 IP 可省略）

手动填 IP 麻烦（电脑连热点后 IP 每次会变），所以加了一条**自动发现**通道：手机广播"谁在？"，电脑回"我是电脑，IP 和端口是 xxx"。手机端只要做了这一步，用户就不用手动输 IP，只填配对码即可。

手机端实现（照着写）：

1. 建一个 UDP socket，设 `SO_BROADCAST`，`sendto` 一条 JSON 到 `255.255.255.255:8766`：
   ```json
   {"type":"discover","v":1,"ts":1731111111123,"from_ip":"192.168.43.15"}
   ```
   `from_ip` 填手机自己的 IPv4（`127.0.0.1` 之外的第一个），电脑靠它选同网段 IP。
2. **连发 3 次**，间隔 200ms（UDP 不保证送达，多发几次稳一点）。
3. 监听同一个 socket，等电脑单播回 `discover_ok`：
   ```json
   {"type":"discover_ok","v":1,"ts":1731111111123,"ip":"192.168.43.1","port":8765,"server_name":"xiao"}
   ```
4. 拿 `ip` + `port` 去走 TCP 建连，剩下的流程和第 2 节完全一样。

| 字段 | 说明 |
| --- | --- |
| `discover.from_ip` | 手机自己的 IP，电脑用它匹配同网段 |
| `discover_ok.ip` | 电脑选出的、与手机同网段的 IP，直接拿它连 TCP |
| `discover_ok.port` | 电脑 TCP 端口，固定 8765 |
| `discover_ok.server_name` | 电脑名，手机上显示"找到了 xxx 的电脑" |

> 注意：
> - 发现走 **UDP，报文不带 4 字节长度前缀**（UDP 数据报自带边界），直接是纯 JSON；只有 TCP 才用长度前缀。别把两套格式搞混。
> - 发现只在「手机热点 / 普通家用 WiFi」这类**无 AP 隔离**的网络里有效；校园网下仍要先按 1.1 开热点。
> - 收到 `discover_ok` 后**仍需用户填配对码**，再走 TCP 建连——发现只解决"IP 是什么"，不解决"你是谁"。

---

## 2. 报文格式（最重要，照着写）

每条消息 = **4 字节长度 + JSON 正文**：

```
┌────────────────────┬──────────────────────────┐
│ 4 字节长度（大端）  │  N 字节 UTF-8 JSON 正文    │
└────────────────────┴──────────────────────────┘
```

- 长度字段：**无符号 32 位大端整数**，只表示 JSON 正文的字节数，**不含**自身 4 字节。
- 正文：UTF-8 编码的 JSON **对象**（不能是数组或裸字符串）。
- 最大长度：65535 字节，超过会被电脑断开。

**为什么带长度**：TCP 是字节流，两次 send 可能被合成一次收到、一次 send 也可能分几次收到（粘包/拆包）。先读 4 字节拿到长度，才知道正文该读多少字节。发送时：先算 `json 字符串的 UTF-8 字节数 N`，先发 4 字节的 N，再发正文。

**公共字段**：所有消息都带这三个，缺一个电脑可能直接忽略或报错：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `type` | string | 消息类型，见第 3、4 节 |
| `v` | int | 协议版本，固定 `1` |
| `ts` | int | 发送时刻的 Unix **毫秒**时间戳，只用于日志对齐，不参与任何决策 |

---

## 3. 手机要发的消息（手机 → 电脑）

### 3.1 `hello` —— 连上后的第一条（只发一次）

```json
{"type":"hello","v":1,"ts":1731111111123,"device_id":"a1b2c3...","device_name":"Pixel 7","pair_code":"123456","app_ver":"1.0"}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `device_id` | string | 手机首次启动生成并持久化的 UUID，用来在日志里区分设备 |
| `device_name` | string | 手机型号，只显示用 |
| `pair_code` | string | 用户输入的 6 位数字配对码 |
| `app_ver` | string | 手机 App 版本号 |

### 3.2 `phone_state` —— 上报播放状态（每秒发一次）

```json
{"type":"phone_state","v":1,"ts":1731111111123,"seq":42,"playing":true,"package":"com.netease.cloudmusic","app_name":"网易云音乐","state_code":3,"has_control":true}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `seq` | int | 自增序号，从 1 开始，用于发现丢包乱序 |
| `playing` | bool | 是否有"正在播放"的合规 App |
| `package` | string | 正在播放的包名；`playing=false` 时传空串 `""` |
| `app_name` | string | App 显示名，只日志/界面用 |
| `state_code` | int | Android `PlaybackState` 常量，见下方取值 |
| `has_control` | bool | 能否下发暂停（Shizuku shell 权限可用，且当前会话可派发暂停） |

`state_code` 取值（直接透传 Android 常量）：

| 值 | 含义 |
| --- | --- |
| 0 | NONE |
| 1 | STOPPED |
| 2 | PAUSED |
| 3 | PLAYING |
| 6 | BUFFERING |
| 7 | ERROR |

**上报节奏（必须遵守，否则电脑会误判）**：

1. 每 1 秒用 shell 命令（`cmd media_session list-sessions`）查一次当前媒体会话，**状态与上次不同就立即发**。
2. **即使没变化，也每 1 秒发一次兜底**——电脑靠这个区分"手机没在播"和"手机掉线了"。
3. 限速：200ms 内最多发 1 条，避免某个 App 频繁抖动刷屏。
4. `playing=true` 的判定：`state_code == 3` 连续读到 2 次（约 2 秒）才认定在播，避免一秒内的提示音误触发。

### 3.3 `pause_ack` —— 执行完暂停后回执（收到一条 pause_cmd 就回一条）

```json
{"type":"pause_ack","v":1,"ts":1731111111123,"cmd_id":7,"ok":true,"state_code":2,"err":""}
```

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `cmd_id` | int | 原样回传 pause_cmd 里的值，用于配对 |
| `ok` | bool | 执行**并回读**后，该 App 是否确实已不在播放 |
| `state_code` | int | 回读到的 `PlaybackState` 常量 |
| `err` | string | 失败原因；成功时传空串（如 `NO_CONTROL` / `STILL_PLAYING` / `APP_GONE`） |

> **必须回读**：`pause()` 是"请求"不是"保证"，个别 App 会忽略或自动续播。回读后 `ok=false` 要如实写进 `err`，不能假装成功。

### 3.4 `pong` —— 收到 `ping` 后原样回时间戳

```json
{"type":"pong","v":1,"ts":1731111111123}
```

收到电脑的 `ping` 就回一条 `pong`，`ts` 回传 `ping` 里的值（电脑用来估往返时间）。

---

## 4. 电脑会发的消息（电脑 → 手机）

### 4.1 `hello_ok` —— 配对通过

```json
{"type":"hello_ok","v":1,"ts":1731111111123,"session_id":"session-1731111111123","server_name":"xiao","heartbeat_s":3}
```

| 字段 | 说明 |
| --- | --- |
| `session_id` | 本次连接的编号，日志用 |
| `server_name` | 电脑名，界面显示用 |
| `heartbeat_s` | 心跳周期秒数，固定 `3`，手机按它定时 ping/pong |

### 4.2 `hello_reject` —— 配对失败（随即被断开）

```json
{"type":"hello_reject","v":1,"ts":1731111111123,"code":"BAD_PAIR_CODE","msg":"配对码错误"}
```

| 字段 | 说明 |
| --- | --- |
| `code` | `BAD_PAIR_CODE`（配对码错）/ `BAD_VERSION`（版本不符）/ `BUSY`（已有别的手机连着） |
| `msg` | 给用户看的中文原因 |

收到后**不重试同一条连接**，把原因显示给用户，让用户重新填配对码 / 升级版本 / 等另一台断开。

### 4.3 `decision` —— 决策结果（只在"该谁播"变化时发）

```json
{"type":"decision","v":1,"ts":1731111111123,"mode":"phone","reason":"PHONE_HIGHER","pc_app":"chrome.exe","phone_app":"com.netease.cloudmusic","pc_priority":5,"phone_priority":20}
```

| 字段 | 说明 |
| --- | --- |
| `mode` | `pc`（电脑播）/ `phone`（手机播）/ `none`（两边都没播） |
| `reason` | 决策依据，见下表 |
| `pc_app` | 电脑侧参与比较的进程名（无则空串） |
| `phone_app` | 手机侧当前包名（无则空串） |
| `pc_priority` | 电脑侧优先级 |
| `phone_priority` | 手机侧优先级 |

`reason` 取值：`ONLY_PC` / `ONLY_PHONE`（只有一侧在播）、`PC_HIGHER` / `PHONE_HIGHER`（优先级高者胜）、`TIE_KEEP_CURRENT`（同分维持现状）、`NONE`（两边都没播）。

手机端拿它**只做显示**（状态页显示"当前由谁出声"），不要拿它做任何动作——真正的动作是下面这条 `pause_cmd`。

### 4.4 `pause_cmd` —— 暂停指令（电脑赢、手机还在播时发）

```json
{"type":"pause_cmd","v":1,"ts":1731111111123,"cmd_id":7,"package":"com.netease.cloudmusic","reason":"PC_WINS"}
```

| 字段 | 说明 |
| --- | --- |
| `cmd_id` | 电脑侧自增的命令号，回 `pause_ack` 时原样带回 |
| `package` | 要暂停的包名 |
| `reason` | 固定 `PC_WINS`，预留扩展 |

收到后：用 shell 权限执行 `cmd media_session dispatch pause`（见第 7 节），回读状态确认已暂停，然后回 `pause_ack`。**同一个 `cmd_id` 只执行一次**（去重），重复收到仍要回 ack。

### 4.5 `ping` —— 心跳探活（每 3 秒）

```json
{"type":"ping","v":1,"ts":1731111111123}
```

收到就回 `pong`。

### 4.6 `error` —— 收到无法处理的消息

```json
{"type":"error","v":1,"ts":1731111111123,"code":"UNKNOWN_TYPE","msg":"未知消息类型：xxx"}
```

`code` 取值：`BAD_FRAME`（帧格式错）、`UNKNOWN_TYPE`、`NOT_AUTHED`（未配对就发业务消息）、`TOO_LARGE`（超长）。收到 `error` **不重连不重试**，记日志即可。

---

## 5. 一次完整流程（时序图）

### 5.0 自动发现（可选，代替手填 IP）

```
手机                                      电脑
 │ UDP discover{from_ip} ───────────────> │ 监听 0.0.0.0:8766（连发 3 次）
 │ <────────────────── UDP discover_ok{ip, port, server_name}
 │ 拿 ip:port 走 TCP connect ───────────> │
```

### 5.1 建连与配对

```
手机                                      电脑
 │ TCP connect ──────────────────────────> │ 监听 0.0.0.0:8765
 │ hello{pair_code, device_id} ─────────> │ 校验配对码 / 版本
 │ <────────────────── hello_ok{session_id, heartbeat_s=3}
 │ 或
 │ <────────────────── hello_reject{code}  （随即断开）
```

### 5.2 正常运行（配对之后）

```
手机                                      电脑
 │ phone_state{playing, package} ───────> │ 每秒收，更新手机状态
 │ ping ───────────────────────────────> │
 │ <──────────────────────────────── pong │
 │ <──────────────────────── decision{...}  （只在 mode 变化时发）
 │ <──────────────────────── pause_cmd{...} （电脑赢且手机在播时）
 │ pause_ack{cmd_id, ok} ───────────────> │
```

### 5.3 超时与断线

| 事件 | 手机该怎么做 |
| --- | --- |
| 连续 6 秒没收到电脑任何报文 | 判定离线，关闭 socket，显示"未连接" |
| 程序退出 / 网络断了 | 关闭 socket |
| 重连 | 退避重试：`1s → 2s → 4s → 8s → 10s`（封顶 10s），成功后重新走 hello 配对 |

---

## 6. 必须遵守的规则清单（最容易踩的坑）

1. **`playing=false` 也要发 `phone_state`**：否则电脑分不清"没在播"和"掉线了"。
2. **包名统一小写**：`com.netease.cloudmusic`，不要大写。
3. **所有消息都带 `type`/`v`/`ts`**，`v` 固定 `1`。
4. **`pause_cmd` 按 `cmd_id` 去重**：同一条指令只执行一次，但重复收到也要回 ack。
5. **`ts` 不要用于任何逻辑**：两端时钟不同步，只写日志。
6. **中文直接放 JSON**（UTF-8），配合长度前缀不会有乱码。
7. **一个 App 可能有多个 MediaSession**：取 `state_code == PLAYING` 的那个上报；都暂停时取最近活动的。
8. **防火墙**：电脑首次运行要允许 `python.exe` 入站（专用网络），否则手机连不上（表现和 AP 隔离一样，先用浏览器访问 `http://电脑IP:8765` 验证网络通不通）。

---

## 7. 手机端读取/控制播放的实现（Shizuku 免 root 方案）

### 7.0 为什么不能直接用 MediaSession API

Android 13（API 33）起，普通 App 调用 `MediaController.getTransportControls().pause()` 去暂停**别的 App** 的播放，需要系统级权限 `android.permission.MEDIA_CONTENT_CONTROL`。这个权限是 `signature|privileged` 级别，普通 App 拿不到（只有系统应用 / 已 root / adb 开发调试临时授予才可能）。所以"直接暂停第三方 App"这条路在现代 Android 上被堵死。

### 7.1 换一条路：拿到 shell 权限，用系统命令读和控

**Shizuku** 是一个开源、免 root 的工具：它通过手机的「无线调试」或「USB + adb」授权，让普通 App 获得 **shell（uid 2000）权限**（华为全系没有「无线调试」，只能用 USB + adb 方式，见 7.2）。有了 shell 权限，App 不直接调 `TransportControls`，而是执行**系统命令**，让系统自己去读状态、派发暂停——完全绕开 `MEDIA_CONTENT_CONTROL` 的限制。

| 要做的事 | shell 命令 | 说明 |
| --- | --- | --- |
| 读"当前在播什么" | `cmd media_session list-sessions` / `dumpsys media_session` | 拿到当前活跃媒体会话的包名和播放状态 |
| 暂停当前播放的 App | `cmd media_session dispatch pause` | 等价按一下耳机暂停键，系统把"暂停"派发给当前出声的 App；也可用 `input keyevent 127` |

> `media_session dispatch KEY` 是官方命令（KEY 可取 play / pause / play-pause / stop / next / previous 等），它是"把媒体键派发给系统"，由系统路由给当前媒体会话，所以不碰第三方控制权限，Android 13+ 也拦不住。

### 7.2 Shizuku 安装与授权（用户操作）

1. 下载安装 Shizuku：
   - 官方 GitHub Releases：<https://github.com/RikkaApps/Shizuku/releases>（下最新 `app-release.apk`）
   - 或 Google Play 搜索 Shizuku（免费），或 F-Droid。
2. 开启「开发者选项」：设置 → 关于手机 → 连续点「版本号」7 次，直到提示已进入开发者模式。
3. 启动 Shizuku，按手机能力二选一：

   **方式 A：有「无线调试」的手机（多数 Android 11+）**
   - 开发者选项里开「无线调试」；
   - Shizuku →「通过无线调试启动」→ 系统「无线调试」里点「使用配对码配对设备」→ 记下 6 位配对码；
   - 下拉通知栏，在 Shizuku 的通知里输入配对码 → 回 Shizuku 点「启动」。

   **方式 B：没有「无线调试」的手机（华为全系都属于这种）**
   - 开发者选项里开「USB 调试」+「仅充电模式下允许 ADB 调试」（华为特有，两个都要开）；
   - 数据线连电脑，手机弹「允许 USB 调试吗」选「始终允许」；
   - 电脑装 adb：`winget install Google.PlatformTools`，`adb devices` 能看到设备；
   - Shizuku →「通过 ADB 启动」→ **复制它显示的那条 adb 命令** → 电脑命令行执行；
   - 回 Shizuku，状态变「运行中」即成功。

4. 之后在手机 App 里同意使用 Shizuku 授权。

> 重启手机后 Shizuku 会显示"未运行"：不用重装。方式 A 重新配对（约 30 秒）；**方式 B（华为）要重新插数据线 + 电脑执行一次启动命令**。锁屏、切 App、关 Shizuku 界面都不用重来。

### 7.3 手机 App 集成与坑

1. 集成：手机端用 **Shizuku SDK**（`dev.rikka.shizuku`）绑定服务后执行 shell 命令；或退而求其次用 Shizuku 官方命令行工具 `rish` 跑 `input keyevent`。
2. **手机重启后授权失效**（华为重启必须重新插 USB 激活），App 要能检测 Shizuku 服务状态并提示用户重新激活。
3. 部分厂商 ROM（MIUI / ColorOS / Flyme）可能杀 Shizuku 后台或限制无线调试，需把 Shizuku 加入电池优化白名单、关闭相关限制。
4. Android 14 起前台服务要声明服务类型（写服务时一并处理），否则后台监听会被杀。
5. **具体代码参考**：见 [IMPLEMENTATION.md](./IMPLEMENTATION.md)——Shizuku 封装、`dumpsys` 解析、帧收发、重连、UDP 发现的 Kotlin 骨架都在里面。

---

## 8. 联调步骤（推荐顺序）

1. 电脑端先跑 `python -m tools.fake_phone`（在 `computer/` 目录、lanchat 环境），它是"假手机"，能模拟手机的全部行为。用假手机把电脑侧调通。
2. 再用真手机 App 替换假手机：手机开热点、电脑连热点 → 填电脑 IP + 配对码 → 观察电脑日志里是否出现 `phone_state`。
3. 打开手机音乐/视频 App，看电脑日志是否上报、是否收到 `decision`；让电脑侧开一个更高优先级的播放器，看手机是否收到 `pause_cmd` 并真的暂停。
