# AGENTS.md

面向在本仓库改代码的助手（DSH / Codex 等）与人类协作者。只写「不看代码就容易踩」的约定，
实现细节与历史坑见 [info.md](info.md)，用户向文档见 [README.md](README.md)。

## 项目

LuckyPeaches 是**单个 Paper/Spigot 后备端插件**（Java 17 目标、Maven、无测试无 CI）：
吃蟠桃永久提升最大生命值（`AttributeModifier`），带多世界隔离、死亡惩罚、SQLite/MySQL 双库、
跨服血量同步（Redis / 委托 SparrowSync）、PlaceholderAPI、CraftEngine 物品、群组服共享配置目录。

- 包名 `com.luckypeaches`，入口 `LuckyPeaches`，`api-version: 1.13`，`depend: [LiuLib]`。
- 主指令 `/luckypeach`（别名 `/luckyp`；`/lp` 留给 LuckPerms，不要加回来）。
- 所有依赖都是 `provided`，运行时由服务端 `plugin.yml: libraries` 下载，**不要打进 jar**。

## 构建与验证

```powershell
# mvn 不在 PATH；构建需要 JDK 21+（pom 里 target 是 17）
$env:JAVA_HOME='C:\Program Files\Java\jdk-25.0.5.1'
& 'C:\Users\17689\AppData\Local\Programs\Apache\maven\apache-maven-3.9.16\bin\mvn.cmd' clean package '-Dlicense.enabled=false'
```

- PowerShell 里 `-Dlicense.enabled=false` **必须带引号**，否则会被拆成两段并报
  `Unknown lifecycle phase ".enabled=false"`。用 `$LASTEXITCODE` 取真实退出码。
- 产物：`target/Liu-LuckyPeaches-<version>.jar`（`finalName` 自定义，版本由 `pom.xml` 单点控制，
  `plugin.yml` 里是 `${project.version}` + 资源过滤）。
- **没有单元测试、没有 CI**：编译通过只等于语法正确。行为验证靠测试服实测
  （`/luckypeach reload`、真实吃桃/死亡/切服/热重载）。改动涉及血量、数据库、跨服逻辑时，
  在回复里说清「哪些场景没有实测」。
- 本机已知坑：`LiuLib:1.0.5` 只存在于本地仓库，其 `_remote.repositories` 曾指向不存在的
  `liuchat-local` 仓库，导致 `Could not find artifact com.liuxingyu:LiuLib:jar:1.0.5`。
  删掉 `~/.m2/repository/com/liuxingyu/LiuLib/1.0.5/` 下的 `_remote.repositories` 与
  `*.lastUpdated` 即可恢复（本机已处理，换机器可能重现）。离线模式 `-o` **不能**绕过该问题。

## 代码地图

| 文件 | 职责 |
|------|------|
| `LuckyPeaches.java` | 入口；**重写 `getConfig()/reloadConfig()/saveConfig()`** 把读写透明重定向到 `shared_config_dir`；配置热重载轮询；`runSync/runAsync/runSyncLater/runAsyncLater` 调度助手 |
| `PeachListener.java` | 核心：`onPreLogin`/`onJoin`/`onQuit`/`onInteract`/`onPlayerDeath`/`onPlayerChangedWorld`/`onExternalDamage`；静态运行时状态都在这里，`clearRuntimeState()` 负责清 |
| `PeachManager.java` | 蟠桃物品创建（LiuLib 规格 / CraftEngine，失败回退原版材质） |
| `DatabaseManager.java` | SQLite/MySQL 双库；表 `<prefix>player_peach_health`、`<prefix>peach_death_cooldown`；`executeQuery(DBAction)` 是唯一的连接使用方式 |
| `RedisSyncManager.java` | 可选的跨服血量快照缓存（不是权威，数据库才是） |
| `PeachCommand.java` | `/luckypeach` 全部子命令，含 `/luckypeach db` 热切换迁移 |
| `BackupManager.java` | 自动备份（SQLite `VACUUM INTO` / MySQL 导出 YML/JSON） |
| `MessageManager.java` | `messages.yml` 的 i18n 与 `%占位符%` |
| `HealthModifierUtil.java` | **所有** modifier 与血量数值收口的唯一入口 |
| `PeachIntegrationAPI.java` | 对外 API（战斗豁免、屏蔽蟠桃加成、清非蟠桃 modifier） |
| `PeachPlaceholder.java` | PlaceholderAPI 扩展（只读 attribute，不查库） |

## 硬性约束（改代码前先读）

1. **线程**：`heal/伤害/attribute/config` 等 Bukkit API 只能在主线程；数据库读写走异步。
   用 `plugin.runSync/runAsync` 系列，不要直接 `getServer().getScheduler()`——助手方法在插件
   disabled 时会静默跳过，避免关服竞态抛 `IllegalStateException`。
2. **连接生命周期**：SQLite 是单条常驻连接（**不要** try-with-resources 关它）；MySQL 是 Hikari
   连接池（必须归还）。新查询一律走 `executeQuery(...)`，不要自己 `getConnection()`。
3. **`contains(key, true)`**：配置做过 `setDefaults`，`contains(key)` 会回退到 defaults 永远为 true，
   缺键补全逻辑会静默失效。所有「这个键用户配过没有」的判断都要传 `true`。
4. **静态状态**：`PeachListener` 的五个 per-player 集合 + `PeachIntegrationAPI.playersInBattle`
   在 `onDisable()` 里清理。**新增静态集合必须同时加进清理方法**，否则热重载后状态残留。
5. **Modifier 收口**：UUID 由固定字符串派生（`"LuckyPeaches"` / `"LuckyPeachesWorldMax"`），
   改字符串会让线上玩家已有 modifier 变孤儿。增删查一律用 `HealthModifierUtil`，
   不要在新位置手写「stream 找 → 移除 → 添加」（`amount <= 0` 时只移除不加）。
6. **血量数值保留 1 位小数**：写库、套 modifier、显示都过
   `HealthModifierUtil.roundToOneDecimal/formatOneDecimal`（`Locale.ROOT`）。
   例外：`current_health` 是有意不取整的真实血量。
7. **右键不要判 `isCancelled()`**：别的插件普遍取消空气右键，加了早退蟠桃就只能对着方块吃
   （v2.2.1 的回归）。蟠桃是管理员发放的消耗品，直接放行。
8. **配置写入留主线程**：`getConfig().set(...)` + `saveConfig()` 必须回主线程执行；
   `/luckypeach db` 的迁移在异步线程做，但换库/写配置回主线程。
   唯一有意的主线程阻塞 I/O 是关服时的 `saveAllOnlinePlayers()`。
9. **热重载不换库**：改 `settings.database.type` 只会打印警告，真正换库必须走 `/luckypeach db`
   （会迁移数据、成功后才写配置）。
10. **屏蔽世界/抑制态下写库**：取加成用 `persistentPeachBonus(player)`，
    不要直接读 modifier（屏蔽世界的 modifier 是 0，会把真实加成写成 0 存库/写快照）。

## 改配置或消息时

- 新增配置键：加进 `src/main/resources/config.yml`（带中文注释）→ 代码用 `getConfig().getX(...)`
  读（共享目录已透明重定向）。默认值要能安全缺省，不要读崩。
- 新增消息：加进 `messages.yml` → 用 `MessageManager` 取值，占位符集中在 README 的占位符表里说明。
  模板**不要出现裸 `%`**（例如 `100%`），会被当格式化占位符，插件靠容错格式化兜底并告警。
- 蟠桃定义在 `peaches.yml`（已从 `config.yml` 拆出，旧键会自动迁移）。

## 发版与提交

- **升版本**：只改 `pom.xml` 的 `<version>`，末位 +1、满 10 进位（`2.3.9 → 2.4.0`）。
  同时更新 `README.md` 的「更新日志」一节（新版本放最上面，写清改了什么、为什么）。
- **提交**：`git` 不在 PATH，用 `C:\Program Files\Git\cmd\git.exe`；单分支 `main`，
  远端 `git@github.com:liuxingyu2001-sys/LuckyPeaches.git`。
  提交信息用中文，风格 `feat|fix|refactor|docs|chore: 描述`，要点多时用第二个 `-m`。
  **只在用户明确要求提交/推送时才提交**（追问「要不要提交」不算授权）。
- 注释、日志、消息一律中文；代码里对「为什么这么写」有坑的地方要留注释（本仓库风格）。

## 文档

| 文件 | 定位 |
|------|------|
| `README.md` | 用户向：功能、命令、权限、配置说明、更新日志 |
| `info.md` | 实现向：架构、线程模型、已知限制、历史上踩过的坑（改动前先扫一眼相关小节） |
| `API使用文档.md` | 对外 `PeachIntegrationAPI` 用法与示例 |

改行为/配置/API 时，同步更新对应文档；`README.md` 的更新日志与 `pom.xml` 版本号必须一致。
