# KJ艾泽拉斯335 · 把魔兽世界服务端塞进一台安卓手机

> 一个不会写代码的人，靠 AI（DSHBox）在业余时间花了两个晚上，把 3.3.5a 的服务端做成了手机 App。
> 手机点一下「启动服务器」，沙箱 → 数据库 → 认证服 → 世界服依次拉起，电脑用客户端输 IP 就能进游戏。

<p align="center">
  <img src="images/01-app-home.jpg" width="300" alt="主页">
  <img src="images/15-game-enter-world.jpg" width="600" alt="进游戏">
</p>

**当前版本：11.3.9** · 只发源码与文档，**不发 APK、不发客户端、不发游戏数据**

[English README](README.en.md) · [开发日志](docs/开发日志.md) · [构建说明](docs/构建说明.md) · [常见问题](docs/常见问题.md)

---

## 一、这东西到底干了啥

- **手机 = 服务器**：APK 里塞了一个 proot 沙箱 + 一份精简 rootfs（Debian 系 arm64），沙箱里跑 `mariadbd`（数据库）、`authserver`（认证服）、`worldserver`（世界服）。
- **电脑 = 客户端**：同一个局域网里，电脑上把 `realmlist.wtf` 改成手机 IP，正常登录、建号、进游戏。
- **手机 App = 遥控器**：主页看四个灯（沙箱/数据库/认证服/世界服），数据库页能建号、查账号、连接诊断；核心页挑 CPU 核数；机器人页调 Playerbot 数量；GM 页直接下 GM 命令；装备页搜装备还能改属性；脚本页丢 `.lua` 进去热重载。

截图里的服务器地址 `192.192.192.15` 就是那台手机在局域网里的 IP。

## 二、先看我做出来的样子（APK 侧，6 张）

<p align="center">
  <img src="images/01-app-home.jpg" width="300" alt="主页：四个灯全绿">
  <img src="images/02-app-database.jpg" width="300" alt="数据库页">
</p>
<p align="center">
  <img src="images/03-app-cpu.jpg" width="300" alt="核心页：CPU 检测与线程分配">
  <img src="images/04-app-bots.jpg" width="300" alt="机器人页">
</p>
<p align="center">
  <img src="images/05-app-gm.jpg" width="300" alt="GM 命令页">
  <img src="images/06-app-lua.jpg" width="300" alt="脚本页">
</p>

- **主页**：沙箱 已启动 / 数据库 运行中 / 认证服 运行中 / 世界服 运行中，右上角四个小方块一一对应，红=没起、黄=启动中、绿=好了。下面是启动事件框，`[soap] GM=3 / 密码 OK` 这种行都是真实回执。
- **数据库页**：能建账号（带 GM 等级）、能按名字查账号、有「连接诊断」直接把 mariadb 的原话贴给你、运行环境显示「已集成（内置）」，不用再手动导入 rootfs。
- **核心页**：现场读 `/sys/devices/system/cpu`，8 核机器显示 8 核、建议 4 核，滑杆上限自动留 1 核给系统。地图线程 / 世界库线程 / 角色库线程都能调，保存写进 `worldserver.conf`。
- **机器人页**：Playerbot 数量滑杆（10~500），内存预估、本机建议上限、阵营比例。截图里是 24 个。
- **GM 页**：`.server info` 直接回 AzerothCore 的版本、在线人数、tick 统计；401 认证失败会告诉你是账号问题还是权限问题。
- **脚本页**：`lua_scripts` 目录列表，能导入能删，点「热重载」就是 `.reload eluna`，不用重启世界服。

## 三、再看真的进游戏了（电脑客户端 + 手机服务器的实拍，10 张）

<p align="center">
  <img src="images/10-game-login.jpg" width="620" alt="登录界面">
  <img src="images/11-game-login2.jpg" width="620" alt="登录界面">
</p>

左边笔记本是客户端，右边手机就是那台服务器，App 上四个灯全绿、内存 4.8G/7.5G 在跑。

<p align="center">
  <img src="images/12-game-create-dk.jpg" width="410" alt="血精灵死亡骑士">
  <img src="images/13-game-create-mage.jpg" width="410" alt="血精灵法师">
  <img src="images/14-game-create-troll.jpg" width="410" alt="巨魔猎人">
</p>

建号没问题：死亡骑士、法师、巨魔猎人，模型、发型、肤色都正常加载。

<p align="center">
  <img src="images/15-game-enter-world.jpg" width="620" alt="进入世界">
  <img src="images/16-game-attack.jpg" width="620" alt="打怪">
</p>
<p align="center">
  <img src="images/17-game-combat.jpg" width="620" alt="战斗">
  <img src="images/18-game-spell.jpg" width="620" alt="法术">
</p>
<p align="center">
  <img src="images/19-game-fight.jpg" width="620" alt="战斗">
</p>

进世界、接任务、打怪、放技能都正常。左下聊天框那句是 Playerbot 模块自己打的：`mod-playerbots https://github.com/mod-playerbots/mod-playerbots`，机器人初始化 0.1 分钟。

## 四、我一个不会写代码的人，是怎么做出来的

说真的，我一开始连 `git` 是什么都不知道。整个过程是这样的：

1. 我只会把「我要什么」讲清楚：状态灯要一一对应、点按钮要能启动、GM 命令要能下、装备要能改属性。
2. 具体的 Java、HTML、SQL、shell 全部交给 **DSHBox 里的 AI** 写，我负责：装到手机上 → 点按钮 → 截图 → 把报错原文丢回去。
3. 报错原文特别重要。比如有一次屏幕上只有一句「解压失败」，AI 让我把日志拉出来，才发现 `env.zip` 被 APK 二次压缩了；还有一次 `cat: not found`，折腾半天才发现沙箱里根本没有 `cat` 这个命令。
4. 就这样一版一版地改，从 11.3 改到 11.3.9，两天业余时间，成了。

所以这个仓库你可以当成一个**「小白 + AI 能走多远」**的样本：代码不用你看懂，但「描述问题 → 拿到证据 → 让 AI 改」这个循环，你得会。

## 五、必须致敬的人：AzerothCore 的开发者

**没有 AzerothCore，这个项目一秒都不存在。**

- [AzerothCore](https://github.com/azerothcore/azerothcore-wotlk) —— 整个 3.3.5a 服务端核心。`worldserver`、`authserver`、SRP6 登录、SOAP 后台、数据库结构、Eluna 脚本接口，全是他们十几年一点点写出来的。我做的事只是「把它搬到手机壳子里」，而且是靠 AI 搬的。
- 他们最厉害的地方不是代码多，而是**规范**：目录结构、配置项命名、SQL 目录组织、模块接口、编码风格，都规规矩矩。正因为规范，AI 才能读懂、才能改对；我这种不懂代码的人，也才敢动。
- [mod-playerbots](https://github.com/mod-playerbots/mod-playerbots) —— 机器人模块，让单机服务器里也有人陪你打怪、喊话，截图里那 24 个「玩家」就是它。
- [mod-eluna](https://github.com/azerothcore/mod-eluna) —— Lua 脚本引擎，脚本页的 `.reload eluna` 热重载就是它。
- 还有 MariaDB、proot、Debian、OpenSSL 的维护者，以及所有在 AzerothCore Discord / 论坛里回答过问题的陌生人。

**如果这个仓库让你觉得「3.3.5a 挺好玩」，请去给 AzerothCore 点个 star，那是真正的工程。**

## 六、仓库里有什么

```
src/            Android 侧 Java（UI、proot 启动器、服务管理、数据库、解压、导入）
assets/         WebView 界面（index.html + app.js）与服务端配置模板（etc/、lua_scripts/）
res/            标题栏布局与图标
build.sh        六步构建脚本（aapt2 → javac → d8 → 组装 → zipalign → apksigner）
docs/           开发日志（每一版修了啥）、构建说明、常见问题、致敬与来源
images/         截图（APK 6 张 + 游戏实拍 10 张）
```

**不放的东西**（很重要，避免仓库变胖也避免出问题）：APK 成品、`env.zip`（59MB rootfs）、`db.zip`（168MB 数据库快照）、`data.zip`（1.2GB 地图数据）、`keystore.jks`（签名私钥）、任何账号密码。

## 七、我自己踩过、也修好的坑（真实记录）

| 症状 | 真正的原因 | 怎么修的 |
|---|---|---|
| 数据库页永远「解压失败」 | `env.zip` 被 APK 以 deflate 压了一遍，59MB 取流在设备上失败 | 打包时改成 STORED 不压缩，读流走 `openFd().createInputStream()` |
| 沙箱没起来，却报「数据库启动失败」 | 启动链里 `sandboxCheck()` 的返回值被丢掉 | 沙箱单独成「第 0 步」，过了才往下；四格灯一一对应 |
| 右上角方块只有红和绿，没有黄 | Java 侧状态只有 0/2，JS 又把 `sbx===1` 二值化 | 原生 + JS 都补三态（未启动/启动中/已启动） |
| 停服后四个灯永远黄 | `ServerStopper` 只改了世界服，没复位另外三个 | finally 里统一复位，状态只认「进程活着 or 正在跑这条链」 |
| 登录服起来了，世界服 35 秒后崩 | OpenSSL 3 默认不带 RC4，`ARC4.cpp:27` 断言失败 | 把 `OPENSSL_CONF`/`OPENSSL_MODULES` 改成沙箱内路径，加载 legacy provider |
| 建号一直「连不上数据库」，可认证服明明活着 | `DbHelper` 只走 unix socket，且用 `2>/dev/null` 把错全丢了 | 先 TCP 再 socket 自动回退，错误原文保留并回显 |
| 每条 SQL 都失败，终端说 `cat: not found` | rootfs 里没有 `cat`，旧实现靠它读结果文件 | 改成 Java 直接读 `rootfs/tmp` 下的 out/err 文件 |
| 装备搜「机织布」搜不到 | 中文名在 `item_template_locale` 的 `locale='zhCN'` 行里，不在 `name` 列 | 联表 zhCN，中英文名、编号一起模糊匹配 |
| 点候选装备弹 `SyntaxError` | 技能字段被拼在了 JSON 对象闭合之后 | 先关数组、塞字段、再关对象（并跑真实代码段验证） |
| GM 命令 401 / `Command can not be empty` | SOAP 账号不存在、参数写成带前缀的 `<ns1:command>` | 启动时自动建 `acore` 并校准 GM=3；参数改成不带前缀的 `<command>` |

更多细节在 [docs/开发日志.md](docs/开发日志.md)。

## 八、你自己想跑起来

这个仓库**只有 App 的源码**，服务端那堆二进制和数据要你自己准备（原因见上：体积太大、也有版权问题）。

大致流程：

1. 准备 rootfs（能跑 `mariadbd` / `authserver` / `worldserver` 的 arm64 Debian 精简环境），打成 `assets/env.zip`。
2. 准备 3.3.5a 的数据库快照与地图数据（`db` 与 `data`）。
3. 按 [docs/构建说明.md](docs/构建说明.md) 跑 `build.sh` 出 APK，装到手机上。
4. 手机端点启动，看四个灯；电脑端把 `realmlist.wtf` 指向手机 IP 就能进。

没有 Android SDK 也能构建（脚本里用的是 aapt2 / d8 / apksigner 的 jar 加 qemu），细节都写在构建说明里。

## 九、声明

- 本仓库**不包含**《魔兽世界》任何客户端文件、游戏资源、地图数据或数据库内容；这些东西的版权归 Blizzard Entertainment 所有。
- 服务端核心 [AzerothCore](https://github.com/azerothcore/azerothcore-wotlk) 以 **AGPL-3.0** 发布，本仓库只存放启动器与界面胶水代码（MIT），不包含其源码。
- 请只在**自己家里、自己的设备上**折腾，别拿去开服收费，也别指望它扛得住几十人。
- 我确实是新手，代码里有 AI 写的痕迹，也有我自己瞎试出来的补丁。发现问题欢迎提 issue，我会把报错原文转给 AI（真的）。

---

<p align="center">
  致敬 <a href="https://github.com/azerothcore/azerothcore-wotlk">AzerothCore</a> 的所有开发者 —— 是你们规范的代码，让一个不会写代码的人也能站在上面盖房子。
</p>
