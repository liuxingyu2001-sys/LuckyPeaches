package com.luckypeaches;

import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

public class PeachListener implements Listener {
    private final LuckyPeaches plugin;
    private final Random random = new Random();

    /** 蟠桃加成 modifier UUID（改动会让线上已有 modifier 失效，不要修改） */
    public static final UUID PEACH_MODIFIER_UUID = HealthModifierUtil.PEACH_MODIFIER_UUID;
    /** 世界最大生命值 modifier UUID（同上） */
    public static final UUID WORLD_MAX_HEALTH_MODIFIER_UUID = HealthModifierUtil.WORLD_MAX_HEALTH_MODIFIER_UUID;

    /** 死亡惩罚消息的容错格式化（见 formatDeathPenaltyMessage 注释） */
    private static final String PLACEHOLDER_PENALTY = "%penalty%";
    private static final String PLACEHOLDER_PEACH_HEALTH = "%peach_health%";

    private static final Set<UUID> playersInDisabledWorld = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.Map<UUID, String> playersMaxHealthWorld = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<UUID, Long> lastDeathTime = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<UUID> eatingPlayers = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final Set<UUID> pendingDeathPenalty = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    /** 右键被取消的诊断列表只打印一次 */
    private static final java.util.concurrent.atomic.AtomicBoolean interactDiagnosticLogged = new java.util.concurrent.atomic.AtomicBoolean(false);
    /** 登录预处理阶段预取的 Redis 快照（异步线程写入，主线程 join 时读取） */
    private static final java.util.Map<UUID, RedisSyncManager.Snapshot> pendingSnapshots = new java.util.concurrent.ConcurrentHashMap<>();
    /** 本服已生效的蟠桃加成变更时间戳；用于防止登录异步校准用旧值覆盖刚吃桃/扣罚的结果 */
    private static final java.util.Map<UUID, Long> lastLocalBonusChange = new java.util.concurrent.ConcurrentHashMap<>();
    /** 登录时被当前上限夹低、待其它插件最大生命加成就位后补回的血量（UUID -> 记录值） */
    private static final java.util.Map<UUID, Double> pendingJoinHealthRestore = new java.util.concurrent.ConcurrentHashMap<>();
    /** 进入屏蔽世界前的血量，离开时用于还原非蟠桃血量（UUID -> 记录值） */
    private static final java.util.Map<UUID, Double> preDisabledWorldHealth = new java.util.concurrent.ConcurrentHashMap<>();
    /** 待补回期间玩家受到真实伤害的标记：有伤害就不再补回，避免把伤害治掉 */
    private static final Set<UUID> healthModifiedExternally = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 原版基础最大生命值：默认只接管这个值，避免覆盖其它插件设置的 base */
    private static final double VANILLA_BASE_MAX_HEALTH = 20.0;

    public PeachListener(LuckyPeaches plugin) {
        this.plugin = plugin;
    }

    /**
     * 清理静态运行时状态。
     *
     * <p>这些集合是 static 的，插件重载（PlugMan / 重启前 onDisable）时若不清理：
     * 玩家记录会跨实例残留，被取消的调度任务里的 UUID 也会永久留在 pendingDeathPenalty
     * 中，导致该玩家之后的退出保存被静默跳过。</p>
     */
    public static void clearRuntimeState() {
        playersInDisabledWorld.clear();
        playersMaxHealthWorld.clear();
        lastDeathTime.clear();
        eatingPlayers.clear();
        pendingDeathPenalty.clear();
        pendingSnapshots.clear();
        lastLocalBonusChange.clear();
        pendingJoinHealthRestore.clear();
        preDisabledWorldHealth.clear();
        healthModifiedExternally.clear();
    }

    // ========== 配置读取辅助 ==========

    /** 该世界是否屏蔽蟠桃加成 */
    private boolean isWorldDisabled(String worldName) {
        if (!plugin.getConfig().getBoolean("world_integration.enabled", true)) {
            return false;
        }
        List<String> disabledWorlds = plugin.getConfig().getStringList("world_integration.disabled_worlds");
        return disabledWorlds.contains(worldName);
    }

    /**
     * 该世界内死亡是否不扣蟠桃血量（{@code settings.death_penalty.no_penalty_worlds}）。
     *
     * <p>命中时死亡惩罚整段跳过：不扣加成、不写冷却表、不发消息。
     * 冷却也不打点，避免"在免罚世界死一次"把之后的正常扣罚挡住。</p>
     */
    private boolean isDeathPenaltyExemptWorld(String worldName) {
        List<String> exemptWorlds = plugin.getConfig().getStringList("settings.death_penalty.no_penalty_worlds");
        return !exemptWorlds.isEmpty() && exemptWorlds.contains(worldName);
    }

    private double getMaxHealthLimit(Player player) {
        double baseLimit = plugin.getConfig().getDouble("settings.max_health_limit", 100.0);
        double maxLimit = baseLimit;

        org.bukkit.configuration.ConfigurationSection vipSection = plugin.getConfig().getConfigurationSection("settings.vip_health_limits");
        if (vipSection != null) {
            for (String key : vipSection.getKeys(false)) {
                if (player.hasPermission("luckypeaches.maxhealth." + key)) {
                    double vipLimit = vipSection.getDouble(key);
                    if (vipLimit > maxLimit) {
                        maxLimit = vipLimit;
                    }
                }
            }
        }
        return maxLimit;
    }

    private double[] getPenaltyConfig(Player player) {
        org.bukkit.configuration.ConfigurationSection penaltyGroups = plugin.getConfig()
            .getConfigurationSection("settings.death_penalty.penalty_groups");

        if (penaltyGroups == null) {
            return new double[]{0.1, 0.5, 5.0};
        }

        double bestPenaltyPercentage = Double.MAX_VALUE;
        double bestMinPenalty = Double.MAX_VALUE;
        double bestMaxPenalty = Double.MAX_VALUE;
        boolean foundPermission = false;

        for (String key : penaltyGroups.getKeys(false)) {
            if (key.equals("default")) {
                continue;
            }

            if (player.hasPermission("luckypeaches.deathpenalty." + key)) {
                double penaltyPercentage = penaltyGroups.getDouble(key + ".penalty_percentage", 0.1);
                double minPenalty = penaltyGroups.getDouble(key + ".min_penalty", 0.5);
                double maxPenalty = penaltyGroups.getDouble(key + ".max_penalty", 5.0);

                if (penaltyPercentage < bestPenaltyPercentage) {
                    bestPenaltyPercentage = penaltyPercentage;
                    bestMinPenalty = minPenalty;
                    bestMaxPenalty = maxPenalty;
                    foundPermission = true;
                }
            }
        }

        if (foundPermission) {
            return new double[]{bestPenaltyPercentage, bestMinPenalty, bestMaxPenalty};
        }

        if (penaltyGroups.contains("default")) {
            double penaltyPercentage = penaltyGroups.getDouble("default.penalty_percentage", 0.1);
            double minPenalty = penaltyGroups.getDouble("default.min_penalty", 0.5);
            double maxPenalty = penaltyGroups.getDouble("default.max_penalty", 5.0);
            return new double[]{penaltyPercentage, minPenalty, maxPenalty};
        }

        return new double[]{0.1, 0.5, 5.0};
    }

    // ========== 登录 / 退出 ==========

    /**
     * 登录预处理（异步线程）：从 Redis 预取跨服血量快照。
     *
     * <p>真正的 modifier / 血量套用在 {@link #onJoin(PlayerJoinEvent)} 主线程里同步完成，
     * 这样就不会出现“先按本地旧血量进入、再异步校准”造成的血量跳变。</p>
     */
    @EventHandler
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        RedisSyncManager redis = plugin.getRedisSyncManager();
        if (redis == null || !redis.isEnabled()) {
            return;
        }
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            pendingSnapshots.remove(event.getUniqueId());
            return;
        }
        RedisSyncManager.Snapshot snapshot = redis.fetch(event.getUniqueId());
        if (snapshot != null) {
            pendingSnapshots.put(event.getUniqueId(), snapshot);
        } else {
            pendingSnapshots.remove(event.getUniqueId());
        }
    }

    /**
     * 记录一次本服已生效的蟠桃加成变更（吃桃 / 死亡惩罚 / 指令）。
     * 登录后的异步数据库校准以此为护栏，避免用较早的读值覆盖新结果。
     */
    public static void markBonusChanged(UUID playerId) {
        if (playerId != null) {
            lastLocalBonusChange.put(playerId, System.currentTimeMillis());
        }
    }

    private static boolean bonusChangedSince(UUID playerId, long sinceMs) {
        Long changedAt = lastLocalBonusChange.get(playerId);
        return changedAt != null && changedAt >= sinceMs;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();

        // 设置基础生命值。
        // 默认只接管“仍为原版默认值(20)”的情况，避免覆盖其它插件通过 setBaseValue 设置的基础生命；
        // 需要无条件接管时把 settings.force_base_max_health 设为 true。
        double baseMaxHealth = plugin.getConfig().getDouble("settings.base_max_health", 20.0);
        AttributeInstance maxHealthAttr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
        if (baseMaxHealth > 0 && maxHealthAttr != null) {
            double currentBase = maxHealthAttr.getBaseValue();
            boolean vanillaDefault = Math.abs(currentBase - VANILLA_BASE_MAX_HEALTH) < 0.001;
            boolean force = plugin.getConfig().getBoolean("settings.force_base_max_health", false);
            if ((vanillaDefault || force) && Math.abs(currentBase - baseMaxHealth) >= 0.001) {
                maxHealthAttr.setBaseValue(baseMaxHealth);
            }
        }

        String worldName = player.getWorld().getName();

        // 优先使用 Redis 快照：在登录主线程内一次性还原最大血量与当前血量，避免异步校准造成的跳变
        RedisSyncManager.Snapshot snapshot = pendingSnapshots.remove(playerId);

        if (isWorldDisabled(worldName)) {
            // 屏蔽世界：移除蟠桃 modifier，但仍需应用世界最大生命值设置
            playersInDisabledWorld.add(playerId);
            PeachIntegrationAPI.cacheBlockedWorldBonus(player);
            HealthModifierUtil.clearPeachBonus(maxHealthAttr);
            if (plugin.isDebug()) {
                plugin.getLogger().info("玩家 " + player.getName() + " 在屏蔽世界中，移除蟠桃加成");
            }
            applyWorldMaxHealth(player, worldName);
            if (!plugin.isHealthDelegatedToSparrow() && snapshot != null && maxHealthAttr != null) {
                // 屏蔽世界内先按降低后的上限还原，并记录源血量供离开时还原非蟠桃部分
                preDisabledWorldHealth.put(playerId, snapshot.currentHealth);
                setHealthQuietly(player, snapshot.currentHealth, maxHealthAttr.getValue());
            }
            plugin.updateHealthScale(player);
            return;
        }

        playersInDisabledWorld.remove(playerId);

        // 快速路径：先用 Redis 快照把 max/current 血量一次性还原，消除异步空窗造成的血条跳变。
        // 注意：快照只是加速层，peach_bonus 的权威值永远是数据库，下面仍会异步校准。
        if (snapshot != null && maxHealthAttr != null) {
            HealthModifierUtil.applyPeachBonus(player, maxHealthAttr, snapshot.peachBonus);
            applyWorldMaxHealth(player, worldName);
            restoreHealthWithPending(player, playerId, snapshot.currentHealth);
            plugin.updateHealthScale(player);
            if (plugin.isDebug()) {
                plugin.getLogger().info("玩家 " + player.getName() + " 使用 Redis 快照登录: bonus="
                    + snapshot.peachBonus + " health=" + snapshot.currentHealth + "/" + maxHealthAttr.getValue());
            }
        }

        // 权威校准：始终异步读取数据库。
        // - 数据库才是持久化真相：即使 Redis 丢失/过期/被外部改库，这里也能把加成纠回正确值；
        // - 没有快照时，current_health 也从数据库还原（旧版本缺的就是这一步）。
        final UUID joiningPlayerId = playerId;
        final boolean appliedFromSnapshot = snapshot != null;
        final long readStartedMs = System.currentTimeMillis();
        plugin.runAsync(() -> {
            DatabaseManager db = plugin.getDatabaseManager();
            if (db == null) {
                return;
            }
            DatabaseManager.PlayerHealthData data = db.loadCompletePlayerData(joiningPlayerId);
            final double dbBonus = data.getPeachBonus();
            // 有快照时快照的 current_health 更接近退出瞬间，优先用快照；无快照才用数据库的
            final double storedHealth = appliedFromSnapshot ? 0.0 : data.getCurrentHealth();

            plugin.runSync(() -> {
                if (!player.isOnline()) return;

                AttributeInstance attr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
                if (attr == null) return;

                // 异步期间玩家可能已进入屏蔽世界，此时不能再套用蟠桃加成
                if (!playersInDisabledWorld.contains(joiningPlayerId)) {
                    if (bonusChangedSince(joiningPlayerId, readStartedMs)) {
                        // 读库期间本地已发生新变更（吃桃/扣罚/指令），以本地为准，只保证不超上限
                        setHealthQuietly(player, player.getHealth(), attr.getValue());
                    } else {
                        // 校验蟠桃 modifier 是否与数据库一致；不一致时以数据库为准修正
                        double currentModifierValue = HealthModifierUtil.getPeachBonus(attr);
                        boolean corrected = false;
                        if (PeachIntegrationAPI.isPeachBonusSuppressed(joiningPlayerId)
                                || Math.abs(currentModifierValue - dbBonus) >= 0.001) {
                            HealthModifierUtil.applyPeachBonus(player, attr, dbBonus);
                            corrected = true;
                            if (plugin.isDebug()) {
                                plugin.getLogger().info("玩家 " + player.getName() + " 登录校准: modifier "
                                    + currentModifierValue + " → " + dbBonus);
                            }
                        }

                        // 当前血量：已委托 SparrowSync 时不自行还原，避免用本插件可能滞后的
                        // current_health 覆盖 SparrowSync 已正确恢复的血量；本插件只校准蟠桃 modifier。
                        if (!plugin.isHealthDelegatedToSparrow()) {
                            if (storedHealth > 0 && Double.isFinite(storedHealth)) {
                                // 无快照：用数据库保存的当前血量还原（不高于最终上限），
                                // 被上限夹低时登记，待其它插件的最大生命加成就位后补回
                                restoreHealthWithPending(player, joiningPlayerId, storedHealth);
                            } else {
                                // 有快照：快照血量已套用；仅在上限变化后向下夹取
                                setHealthQuietly(player, player.getHealth(), attr.getValue());
                            }
                        }

                        // 校正后同步刷新 Redis，使快照与数据库一致（失败不影响主流程）
                        if (corrected) {
                            RedisSyncManager redis = plugin.getRedisSyncManager();
                            if (redis != null && redis.isEnabled()) {
                                redis.storePlayer(player);
                            }
                        }
                    }
                }

                // 使用当前实际所在世界，避免异步期间切换世界后套用旧世界设置
                applyWorldMaxHealth(player, player.getWorld().getName());
                plugin.updateHealthScale(player);
            });
        });
    }

    /**
     * 仅在数值确实变化时设置血量，并把目标值夹在 [1, max] 之间。
     *
     * <p>{@code health <= 0}（无记录 / 死亡时落库）或非法时直接跳过，避免把玩家设成 1 血；
     * 仅在数值确实变化时写入，避免不必要的客户端血条同步。</p>
     */
    private void setHealthQuietly(Player player, double health, double max) {
        if (player.isDead() || !Double.isFinite(health) || health <= 0) {
            return;
        }
        double target = Math.max(1.0, Math.min(health, max));
        if (Math.abs(player.getHealth() - target) > 0.001) {
            player.setHealth(target);
        }
    }

    /**
     * 还原当前血量，并在“被当前上限夹低”时登记一次延迟补回。
     *
     * <p>登录瞬间其它插件的最大生命加成往往还没应用，{@code attr.getValue()} 偏低，
     * 直接夹取会把非蟠桃血量永久压低。这里先按当前上限尽量还原，同时登记延迟任务：
     * 待其它插件把上限抬起来后，再补回到记录值（且不高于当时的真实上限）。</p>
     */
    private void restoreHealthWithPending(Player player, UUID playerId, double recordedHealth) {
        if (!Double.isFinite(recordedHealth) || recordedHealth <= 0) {
            return;
        }
        AttributeInstance attr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
        if (attr == null) {
            return;
        }
        double max = attr.getValue();
        setHealthQuietly(player, recordedHealth, max);
        if (recordedHealth > max + 0.001) {
            pendingJoinHealthRestore.put(playerId, recordedHealth);
            long delay = Math.max(1L, plugin.getConfig().getLong("settings.join_health_restore_delay_ticks", 40L));
            plugin.runSyncLater(() -> reconcileRestoredHealth(player, playerId), delay);
        }
    }

    /**
     * 延迟补回登录时被夹低的血量。若玩家期间受到真实伤害则放弃补回，避免把伤害治掉。
     */
    private void reconcileRestoredHealth(Player player, UUID playerId) {
        Double recorded = pendingJoinHealthRestore.remove(playerId);
        if (recorded == null) {
            return;
        }
        if (!player.isOnline() || player.isDead()) {
            healthModifiedExternally.remove(playerId);
            return;
        }
        if (healthModifiedExternally.remove(playerId)) {
            return; // 已有真实伤害，保持现状
        }
        AttributeInstance attr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
        if (attr == null) {
            return;
        }
        double target = Math.min(recorded, attr.getValue());
        double before = player.getHealth();
        if (target > before + 0.001) {
            player.setHealth(target);
            plugin.updateHealthScale(player);
            if (plugin.isDebug()) {
                plugin.getLogger().info("玩家 " + player.getName() + " 登录血量补回: " + before + " → " + target);
            }
        }
    }

    /** 待补回血量期间玩家受到真实伤害：标记后不再补回，避免把伤害治疗掉 */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExternalDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player)) {
            return;
        }
        UUID playerId = player.getUniqueId();
        if (pendingJoinHealthRestore.containsKey(playerId) || preDisabledWorldHealth.containsKey(playerId)) {
            healthModifiedExternally.add(playerId);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        final UUID playerId = player.getUniqueId();
        final String playerName = player.getName();
        // 退出前恢复蟠桃 modifier。默认只恢复上限、保留真实血量（不能像战斗结束那样补满，
        // 否则会把“满血”当成真实血量写库）；确需补满可开启 settings.suppressed_restore_health。
        if (plugin.getConfig().getBoolean("settings.suppressed_restore_health", false)) {
            PeachIntegrationAPI.setPeachBonusSuppressed(player, false);
        } else {
            PeachIntegrationAPI.restoreSuppressedBonusKeepingHealth(player);
        }
        final double currentHealth = player.getHealth();

        playersInDisabledWorld.remove(playerId);
        playersMaxHealthWorld.remove(playerId);
        eatingPlayers.remove(playerId);
        lastDeathTime.remove(playerId);
        PeachIntegrationAPI.clearBattleStatus(playerId);
        PeachIntegrationAPI.clearBlockedWorldBonus(playerId);
        pendingSnapshots.remove(playerId);
        lastLocalBonusChange.remove(playerId);
        pendingJoinHealthRestore.remove(playerId);
        preDisabledWorldHealth.remove(playerId);
        healthModifiedExternally.remove(playerId);

        // 跨服快照：先同步落 Redis（通常 < 1ms），确保切服时目标服登录能立刻读到最新血量；
        // 数据库写入仍然异步，二者互不阻塞
        AttributeInstance quitAttr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
        final double quitBonus = PeachIntegrationAPI.persistentPeachBonus(player);
        final double quitMax = quitAttr == null ? currentHealth : quitAttr.getValue();
        final double quitHealth = currentHealth > 0 ? currentHealth : quitMax;
        final String quitWorld = player.getWorld().getName();
        RedisSyncManager redis = plugin.getRedisSyncManager();
        if (redis != null && redis.isEnabled()) {
            redis.store(playerId, playerName, quitBonus, quitHealth, quitMax, quitWorld);
        }

        // 异步保存到数据库，延迟1秒执行以确保其他插件处理完成
        plugin.runAsyncLater(() -> {
            // 如果死亡惩罚正在处理中，跳过保存以避免覆盖惩罚结果
            if (pendingDeathPenalty.contains(playerId)) {
                return;
            }
            DatabaseManager db = plugin.getDatabaseManager();
            if (db == null) {
                return;
            }
            // 只更新 current_health：绝不重写 peach_bonus，
            // 否则数据库卡顿时这次"读旧值再写回"会把并发的吃桃/死亡惩罚结果覆盖掉
            boolean updated = db.updateCurrentHealth(playerId, quitHealth);
            // 数据库写成功后再补一次 Redis：退出瞬间的 Redis 写失败也能收敛，避免快照长期陈旧
            if (updated) {
                RedisSyncManager r = plugin.getRedisSyncManager();
                if (r != null && r.isEnabled()) {
                    r.store(playerId, playerName, quitBonus, quitHealth, quitMax, quitWorld);
                }
            }
        }, 20L); // 延迟1秒（20 ticks）
    }

    // ========== 吃桃 ==========

    @EventHandler
    public void onInteract(PlayerInteractEvent event) {
        // 仅处理右键点击
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;

        // 这里**故意不检查 event.isCancelled()**：
        // 服务端本身不会取消空气右键（CraftEventFactory 以 DEFAULT 构造），但服务器上其它插件
        // 常常会把"对着空气右键"整个取消掉（自定义物品/拦截类插件、区域插件的 use 判定等），
        // 一旦尊重该取消，玩家就必须对着方块右键才吃得下蟠桃（v2.2.1 引入的回归）。
        // 蟠桃是管理员发放的消耗品，直接放行即可；debug 模式下会打印诊断，便于排查是谁取消的。
        if (event.isCancelled() && plugin.isDebug()) {
            logInteractCancellationDiagnostics(event);
        }

        ItemStack item = event.getItem();
        if (item == null) return;

        PeachManager.PeachConfig config = plugin.getPeachManager().getPeachFromItem(item);
        if (config == null) {
            if (plugin.isDebug()) {
                plugin.getLogger().info("[PeachListener] 未识别为蟠桃: " + item.getType());
            }
            return;
        }

        Player player = event.getPlayer();

        // 屏蔽世界不允许使用
        if (isWorldDisabled(player.getWorld().getName())) {
            player.sendMessage(plugin.getMessageManager().getPrefixedMessage("world_disabled"));
            event.setCancelled(true);
            return;
        }

        // 取消原版动作（如吃苹果）
        event.setCancelled(true);

        AttributeInstance maxHealthAttr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
        if (maxHealthAttr == null) return;

        // 检查动态上限（基础生命值 + 蟠桃加成，排除世界最大生命值 modifier）
        // 否则在设置了 world_max_health 的世界中总生命值恒 ≥ 上限，无法吃桃
        double limit = getMaxHealthLimit(player);
        double currentPeachBonus = HealthModifierUtil.getPeachBonus(maxHealthAttr);
        double currentTotalHealth = maxHealthAttr.getBaseValue() + currentPeachBonus;
        // 单种蟠桃的食用门槛：仅超过时禁止，受伤不会绕过，VIP 也不能豁免。
        if (config.maxConsumeHealth > 0 && currentTotalHealth > config.maxConsumeHealth) {
            player.sendMessage(plugin.getMessageManager().getPrefixedReplacedMessage("peach_health_limit_reached",
                "%peach%", config.displayName,
                "%limit%", HealthModifierUtil.formatOneDecimal(config.maxConsumeHealth),
                "%health%", HealthModifierUtil.formatOneDecimal(currentTotalHealth),
                PLACEHOLDER_PEACH_HEALTH, HealthModifierUtil.formatOneDecimal(currentPeachBonus)));
            return;
        }
        if (currentTotalHealth >= limit) {
            player.sendMessage(plugin.getMessageManager().getPrefixedReplacedMessage("max_health_reached",
                PLACEHOLDER_PEACH_HEALTH, HealthModifierUtil.formatOneDecimal(currentPeachBonus)));
            return;
        }

        // 防止异步间隙重复吃桃绕过上限检查
        UUID playerId = player.getUniqueId();
        if (eatingPlayers.contains(playerId)) {
            return;
        }

        // 消耗一个物品
        if (item.getAmount() > 1) {
            item.setAmount(item.getAmount() - 1);
        } else if (event.getHand() == EquipmentSlot.HAND) {
            player.getInventory().setItemInMainHand(null);
        } else {
            player.getInventory().setItemInOffHand(null);
        }

        // 判定概率（用 < 而不是 <=，避免 chance: 0 时极小概率仍然成功）
        if (random.nextDouble() < config.chance) {
            eatingPlayers.add(playerId);
            // 主线程捕获当前血量和玩家名，异步保存数据库
            final double currentHealth = player.getHealth();
            final String playerName = player.getName();
            plugin.runAsync(() -> {
                // 同一次逻辑只取一次管理器：热切换数据库期间引用会被替换，
                // 分别调用可能"从旧库读、往新库写"
                final DatabaseManager db = plugin.getDatabaseManager();
                // 读-加-写在同一把锁内完成，避免与死亡惩罚等并发写入互相覆盖
                Double updated = db == null ? null
                    : db.addPeachBonus(playerId, playerName, config.healthBonus, currentHealth);

                if (updated == null) {
                    // 数据库写入失败：把吃掉的蟠桃退还给玩家，避免白白损失
                    eatingPlayers.remove(playerId);
                    refundPeach(player, config);
                    return;
                }

                // 加成已落库：打上本地变更标记，防止同时进行的登录校准用旧值覆盖
                markBonusChanged(playerId);

                final double newPeachBonus = updated;

                // 在主线程中应用peach_bonus
                plugin.runSync(() -> {
                    try {
                        if (!player.isOnline()) return;

                        // 使用AttributeModifier应用peach_bonus，不修改基础生命值
                        AttributeInstance attr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
                        if (attr == null) return;

                        // 异步间隙玩家可能已进入屏蔽世界，此时不套用加成（数值已入库，离开屏蔽世界后恢复）
                        if (!playersInDisabledWorld.contains(playerId)) {
                            // 保存当前血量，防止移除 modifier 时被截断
                            double healthBefore = player.getHealth();
                            HealthModifierUtil.applyPeachBonus(player, attr, newPeachBonus);

                            // 恢复血量到新上限以内
                            player.setHealth(Math.min(healthBefore + config.healthBonus, attr.getValue()));

                            // 更新缩放
                            plugin.updateHealthScale(player);
                        }

                        // 跨服快照：吃桃后立刻刷新，防止“刚吃完就切服”读到旧值
                        RedisSyncManager redis = plugin.getRedisSyncManager();
                        if (redis != null && redis.isEnabled()) {
                            redis.storePlayer(player);
                        }

                        // 粒子效果
                        if (plugin.getConfig().getBoolean("settings.enable_particles", true)) {
                            player.spawnParticle(Particle.HEART, player.getLocation().add(0, 1, 0), 15, 0.5, 0.5, 0.5, 0.1);
                            player.spawnParticle(Particle.HAPPY_VILLAGER, player.getLocation().add(0, 1, 0), 10, 0.5, 0.5, 0.5, 0.1);
                        }

                        // 成功音效
                        playConfiguredSound(player, "settings.success_sound", "ENTITY_PLAYER_LEVELUP", 1.2f);

                        // 格式化健康值显示，保留一位小数
                        player.sendMessage(plugin.getMessageManager().getPrefixedReplacedMessage("success",
                            "%bonus%", HealthModifierUtil.formatOneDecimal(config.healthBonus),
                            PLACEHOLDER_PEACH_HEALTH, HealthModifierUtil.formatOneDecimal(newPeachBonus)));
                    } finally {
                        eatingPlayers.remove(playerId);
                    }
                });
            });
        } else {
            // 失败音效
            playConfiguredSound(player, "settings.fail_sound", "BLOCK_GLASS_BREAK", 0.8f);

            player.sendMessage(plugin.getMessageManager().getPrefixedReplacedMessage("fail",
                PLACEHOLDER_PEACH_HEALTH, HealthModifierUtil.formatOneDecimal(currentPeachBonus)));
        }
    }

    /**
     * 数据库写入失败时把吃掉的蟠桃退回（背包满则掉落在原地）
     */
    private void refundPeach(Player player, PeachManager.PeachConfig config) {
        plugin.runSync(() -> {
            if (!player.isOnline()) {
                return;
            }
            ItemStack refund = plugin.getPeachManager().createPeachItem(config.id, 1);
            if (refund == null) {
                return;
            }
            java.util.Map<Integer, ItemStack> leftover = player.getInventory().addItem(refund);
            for (ItemStack drop : leftover.values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), drop);
            }
            player.sendMessage(plugin.getMessageManager().getPrefixedMessage("eat_save_failed"));
        });
    }

    /**
     * 诊断：右键事件在到达本插件之前已被别的插件取消。
     *
     * <p>只在 debug 模式触发；第一次会列出所有未设置 ignoreCancelled 的 PlayerInteractEvent 监听插件
     * （ignoreCancelled=true 的监听器不可能取消事件），据此可以定位是哪个插件把空气右键拦掉了。</p>
     */
    private void logInteractCancellationDiagnostics(PlayerInteractEvent event) {
        plugin.getLogger().info("[诊断] 玩家 " + event.getPlayer().getName() + " 的蟠桃右键事件已被其它插件取消"
            + "（action=" + event.getAction() + ", useInteractedBlock=" + event.useInteractedBlock()
            + ", useItemInHand=" + event.useItemInHand() + "），仍按蟠桃处理。");

        if (!interactDiagnosticLogged.compareAndSet(false, true)) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (org.bukkit.plugin.RegisteredListener listener : event.getHandlers().getRegisteredListeners()) {
            if (listener.isIgnoringCancelled()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(listener.getPlugin().getName()).append('(').append(listener.getPriority()).append(')');
        }
        plugin.getLogger().info("[诊断] PlayerInteractEvent 监听者（ignoreCancelled=false，按注册顺序）: " + sb);
        plugin.getLogger().info("[诊断] 取消事件的插件必然是上面列表中排在本插件（NORMAL/NORMAL）之前的那几个。");
    }

    /**
     * 播放配置里的音效，配置值非法时只忽略音效，不影响主流程
     */
    private void playConfiguredSound(Player player, String configPath, String defaultSound, float pitch) {
        try {
            Sound sound = Sound.valueOf(plugin.getConfig().getString(configPath, defaultSound));
            player.playSound(player.getLocation(), sound, 1.0f, pitch);
        } catch (IllegalArgumentException ignored) {
            // 配置了不存在的音效名，静默忽略
        }
    }

    // ========== 死亡惩罚 ==========

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerDeath(PlayerDeathEvent event) {
        if (!plugin.getConfig().getBoolean("settings.death_penalty.enabled", true)) {
            return;
        }

        final Player player = event.getEntity();

        // 指定世界内死亡不掉蟠桃血量：整段跳过（不扣罚、不写冷却表、不发消息）
        if (isDeathPenaltyExemptWorld(player.getWorld().getName())) {
            if (plugin.isDebug()) {
                plugin.getLogger().info("玩家 " + player.getName() + " 在免罚世界 "
                    + player.getWorld().getName() + " 死亡，跳过死亡惩罚");
            }
            return;
        }

        AttributeInstance maxHealthAttr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
        if (maxHealthAttr == null) return;

        // 战斗中不扣蟠桃血
        if (PeachIntegrationAPI.isPlayerInBattle(player.getUniqueId())) {
            return;
        }

        // 没有蟠桃加成（含屏蔽世界已移除的情况）不扣血
        if (HealthModifierUtil.getPeachBonus(maxHealthAttr) <= 0) {
            return;
        }

        final UUID playerId = player.getUniqueId();
        long currentTime = System.currentTimeMillis();
        long deathCooldown = plugin.getConfig().getLong("settings.death_penalty.death_cooldown_ms", 10000);

        Long lastDeath = lastDeathTime.get(playerId);
        if (lastDeath != null && (currentTime - lastDeath) < deathCooldown) {
            player.sendMessage(plugin.getMessageManager().getPrefixedMessage("death_cooldown"));
            return;
        }

        lastDeathTime.put(playerId, currentTime);

        // 同步打标记：标记必须覆盖"死亡 → 异步扣罚写入完成"的整个窗口。
        // 如果只在异步任务里打标记，玩家死亡后立刻退出/切服时，退出保存可能抢在扣罚写入之前，
        // 把旧加成写回去，导致这次死亡惩罚白白失效（可被"死了就秒退"利用）。
        // 每一个不扣罚的出口都要负责移除该标记。
        pendingDeathPenalty.add(playerId);

        double healthThreshold = plugin.getConfig().getDouble("settings.death_penalty.health_threshold", 50.0);

        double[] penaltyConfig = getPenaltyConfig(player);
        double penaltyPercentage = penaltyConfig[0];
        double minPenalty = penaltyConfig[1];
        double maxPenalty = penaltyConfig[2];

        final String playerName = player.getName();
        final long deathTime = currentTime;
        plugin.runAsync(() -> {
            final DatabaseManager db = plugin.getDatabaseManager();
            if (db == null) {
                pendingDeathPenalty.remove(playerId);
                return;
            }
            try {
                // 跨服冷却校验：本服内存里可能没有记录（切服/重进/假死后被转移过来），
                // 但共享库里记着上一次扣罚时间。假死导致同一次死亡在两个服各触发一次
                // PlayerDeathEvent 时，靠这里拦住第二次扣除。
                long lastPenalty = db.getLastPenaltyMs(playerId);
                if (lastPenalty > 0 && (deathTime - lastPenalty) < deathCooldown) {
                    pendingDeathPenalty.remove(playerId);
                    plugin.runSync(() -> {
                        if (player.isOnline()) {
                            player.sendMessage(plugin.getMessageManager().getPrefixedMessage("death_cooldown"));
                        }
                    });
                    if (plugin.isDebug()) {
                        plugin.getLogger().info("玩家 " + playerName + " 处于跨服死亡冷却中（"
                            + (deathTime - lastPenalty) + "ms < " + deathCooldown + "ms），本次不扣罚");
                    }
                    return;
                }

                DatabaseManager.PlayerHealthData healthData = db.loadCompletePlayerData(playerId);
                double currentPeachBonus = healthData.getPeachBonus();

                // 检查蟠桃加成是否超过阈值（而不是检查总生命值）
                if (currentPeachBonus <= healthThreshold || currentPeachBonus <= 0) {
                    pendingDeathPenalty.remove(playerId);
                    return;
                }

                // 扣罚值与剩余加成都归一为 1 位小数：否则“扣除 1%”会算出 2621.75960666 这类长小数，
                // 而且消息里显示的扣罚值与实际扣减量会对不上（显示 26.5，实际扣了 26.4）
                double penalty = HealthModifierUtil.roundToOneDecimal(
                    Math.max(minPenalty, Math.min(maxPenalty, currentPeachBonus * penaltyPercentage)));
                final double newPeachBonus = HealthModifierUtil.roundToOneDecimal(
                    Math.max(0, currentPeachBonus - penalty));

                // 写入扣罚结果，同时记录冷却时间戳（保留 current_health）
                if (!db.saveDeathPenalty(playerId, newPeachBonus, deathTime)) {
                    // 写库失败就不能改本地 modifier，否则数据库与玩家血条会不一致
                    plugin.getLogger().severe("死亡惩罚写入失败，本次不扣罚: " + playerName);
                    pendingDeathPenalty.remove(playerId);
                    return;
                }

                // 扣罚已落库：打上本地变更标记，防止同时进行的登录校准用旧值覆盖
                markBonusChanged(playerId);

                long restoreDelay = plugin.getConfig().getLong("settings.death_penalty.restore_delay_ticks", 2L);
                plugin.runSyncLater(() -> {
                    try {
                        if (!player.isOnline()) return;
                        AttributeInstance attr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
                        if (attr != null) {
                            // 屏蔽世界中不套用加成，只更新数据库与提示
                            if (!playersInDisabledWorld.contains(playerId)) {
                                HealthModifierUtil.applyPeachBonus(player, attr, newPeachBonus);
                                plugin.updateHealthScale(player);
                                player.setHealth(Math.min(player.getHealth(), attr.getValue()));
                            }
                            // 只更新血量列：加成上一步已经写过绝对值，
                            // 这里再写一次会在并发吃桃时把新加成覆盖回去
                            db.updateCurrentHealth(playerId, player.getHealth());

                            // 跨服快照：死亡惩罚后刷新，避免玩家立刻切服后血量回流
                            RedisSyncManager redis = plugin.getRedisSyncManager();
                            if (redis != null && redis.isEnabled()) {
                                redis.storePlayer(player);
                            }

                            String penaltyMsg = plugin.getMessageManager().getPrefixedMessage("death_penalty");
                            player.sendMessage(formatDeathPenaltyMessage(penaltyMsg, penalty, newPeachBonus));
                        }
                    } finally {
                        pendingDeathPenalty.remove(playerId);
                    }
                }, restoreDelay);
            } catch (Exception e) {
                pendingDeathPenalty.remove(playerId);
                plugin.getLogger().severe("死亡惩罚处理失败: " + e.getMessage());
            }
        });
    }

    /**
     * 容错格式化死亡惩罚消息。
     *
     * <p>新版模板使用 {@code %penalty%} / {@code %peach_health%}；
     * 旧版模板是 {@code %.1f / %.1f}，仍然兼容。
     * 管理员改坏模板（例如写了一个裸 {@code %}）时 {@link String#format} 会抛异常并打断主线程任务，
     * 这里兜底成原样发送。</p>
     */
    private String formatDeathPenaltyMessage(String template, double penalty, double remaining) {
        if (template.contains(PLACEHOLDER_PENALTY) || template.contains(PLACEHOLDER_PEACH_HEALTH)) {
            return template
                .replace(PLACEHOLDER_PENALTY, HealthModifierUtil.formatOneDecimal(penalty))
                .replace(PLACEHOLDER_PEACH_HEALTH, HealthModifierUtil.formatOneDecimal(remaining));
        }
        try {
            // 旧模板里如果用的是 %s 而不是 %.1f，也拿到 1 位小数值
            return String.format(template,
                HealthModifierUtil.roundToOneDecimal(penalty),
                HealthModifierUtil.roundToOneDecimal(remaining));
        } catch (java.util.IllegalFormatException e) {
            plugin.getLogger().warning("death_penalty 消息模板格式错误，已按原文发送: " + e.getMessage());
            return template;
        }
    }

    // ========== 世界切换 ==========

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        String newWorld = player.getWorld().getName();

        if (!plugin.getConfig().getBoolean("world_integration.enabled", true)) {
            // 功能关闭时清掉可能残留的屏蔽状态记录（下次开启时会重新判定）
            playersInDisabledWorld.remove(player.getUniqueId());
        } else if (isWorldDisabled(newWorld)) {
            handleEnterDisabledWorld(player);
        } else {
            handleLeaveDisabledWorld(player);
        }

        applyWorldMaxHealth(player, newWorld);
    }

    /**
     * 配置热重载后刷新所有在线玩家的世界相关状态。
     *
     * <p>屏蔽世界列表 / 世界最大生命值配置变更后，站在受影响世界里的玩家
     * 原本要等下次切世界才会生效，这里立即修正。</p>
     */
    public void refreshWorldStateForOnlinePlayers() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            String worldName = player.getWorld().getName();
            if (!plugin.getConfig().getBoolean("world_integration.enabled", true)) {
                playersInDisabledWorld.remove(player.getUniqueId());
            } else if (isWorldDisabled(worldName)) {
                handleEnterDisabledWorld(player);
            } else {
                handleLeaveDisabledWorld(player);
            }
            applyWorldMaxHealth(player, worldName);
        }
    }

    /**
     * 处理玩家进入屏蔽世界
     */
    private void handleEnterDisabledWorld(Player player) {
        UUID playerUuid = player.getUniqueId();

        if (playersInDisabledWorld.contains(playerUuid)) {
            return;
        }

        playersInDisabledWorld.add(playerUuid);

        AttributeInstance attr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
        if (attr != null) {
            double healthBefore = player.getHealth();
            // 记住进入前血量，离开屏蔽世界时用于还原（避免非蟠桃血量被永久压低）
            preDisabledWorldHealth.put(playerUuid, healthBefore);
            // 先缓存真实加成，再移除蟠桃 modifier（避免退出快照写成 0）
            PeachIntegrationAPI.cacheBlockedWorldBonus(player);
            HealthModifierUtil.clearPeachBonus(attr);
            plugin.updateHealthScale(player);

            // 立即同步血量到新上限，防止血量断崖触发客户端假死
            double newMax = attr.getValue();
            if (plugin.getConfig().getBoolean("world_integration.restore_full_health_on_enter", false)) {
                player.setHealth(newMax);
            } else {
                player.setHealth(Math.min(healthBefore, newMax));
            }
        }
    }

    /**
     * 处理玩家离开屏蔽世界
     */
    private void handleLeaveDisabledWorld(Player player) {
        UUID playerUuid = player.getUniqueId();

        if (!playersInDisabledWorld.contains(playerUuid)) {
            return;
        }

        playersInDisabledWorld.remove(playerUuid);
        PeachIntegrationAPI.clearBlockedWorldBonus(playerUuid);
        // 取出进入屏蔽世界前的血量，离开时用于还原非蟠桃血量
        final Double recordedPreHealth = preDisabledWorldHealth.remove(playerUuid);

        UUID playerId = player.getUniqueId();
        plugin.runAsync(() -> {
            DatabaseManager db = plugin.getDatabaseManager();
            if (db == null) {
                return;
            }
            double peachBonus = db.loadCompletePlayerData(playerId).getPeachBonus();

            if (peachBonus <= 0) {
                return;
            }

            long delayTicks = plugin.getConfig().getLong("world_integration.restore_health_delay_ticks", 60L);
            plugin.runSyncLater(() -> {
                // 检查玩家是否重新进入了屏蔽世界或已离线
                if (!player.isOnline() || playersInDisabledWorld.contains(playerUuid)) {
                    return;
                }
                AttributeInstance attr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);
                if (attr == null) {
                    return;
                }
                HealthModifierUtil.applyPeachBonus(player, attr, peachBonus);
                plugin.updateHealthScale(player);

                boolean suppressed = PeachIntegrationAPI.isPeachBonusSuppressed(player.getUniqueId());
                boolean restoreFull = plugin.getConfig().getBoolean("world_integration.restore_full_health_on_exit", true);
                boolean externallyModified = healthModifiedExternally.remove(playerId);
                if (!suppressed && restoreFull) {
                    player.setHealth(attr.getValue());
                } else if (!suppressed && !externallyModified && recordedPreHealth != null
                        && !player.isDead() && player.getHealth() > 0) {
                    // 不补满时，至少还原进屏蔽世界前的血量（不高于新上限）
                    double target = Math.min(recordedPreHealth, attr.getValue());
                    if (target > player.getHealth() + 0.001) {
                        player.setHealth(target);
                    }
                }
            }, delayTicks);
        });
    }

    /**
     * 检查玩家是否在屏蔽世界中
     */
    public static boolean isPlayerInDisabledWorld(UUID playerUuid) {
        return playersInDisabledWorld.contains(playerUuid);
    }

    /**
     * 应用世界最大生命值设置。
     *
     * <p>功能关闭或世界未配置时，会移除残留的世界最大生命值 modifier，
     * 避免配置改动后旧 modifier 一直挂在玩家身上。</p>
     */
    private void applyWorldMaxHealth(Player player, String worldName) {
        UUID playerUuid = player.getUniqueId();
        AttributeInstance attr = player.getAttribute(Attribute.GENERIC_MAX_HEALTH);

        if (!plugin.getConfig().getBoolean("world_max_health.enabled", true)) {
            playersMaxHealthWorld.remove(playerUuid);
            if (attr != null && HealthModifierUtil.getAmount(attr, WORLD_MAX_HEALTH_MODIFIER_UUID) > 0) {
                HealthModifierUtil.clearWorldMaxBonus(attr);
                plugin.updateHealthScale(player);
            }
            return;
        }

        org.bukkit.configuration.ConfigurationSection section =
            plugin.getConfig().getConfigurationSection("world_max_health.worlds");
        boolean configured = section != null
            && section.getValues(false).containsKey(worldName);

        if (!configured) {
            if (playersMaxHealthWorld.remove(playerUuid) != null) {
                handleLeaveMaxHealthWorld(player, attr);
            }
            return;
        }

        double maxHealth = plugin.getConfig().getDouble("world_max_health.worlds." + worldName);
        // 配置的是“该世界的总最大生命值”：要减去除世界上限 modifier 外的所有贡献
        // （基础值 + 蟠桃加成 + 其它插件 modifier），否则叠加后会顶穿/算错世界上限。
        double currentWorldBonus = attr == null ? 0.0
            : HealthModifierUtil.getAmount(attr, WORLD_MAX_HEALTH_MODIFIER_UUID);
        double worldBonus = attr != null ? maxHealth - (attr.getValue() - currentWorldBonus) : 0;

        // 世界没变**且** modifier 数值已经正确时才跳过；
        // 只比较世界名会让 /luckypeach world setmax 与配置热重载对当前世界的玩家完全失效
        if (worldName.equals(playersMaxHealthWorld.get(playerUuid)) && attr != null) {
            double desired = Math.max(0.0, worldBonus);
            double current = HealthModifierUtil.getAmount(attr, WORLD_MAX_HEALTH_MODIFIER_UUID);
            if (Math.abs(current - desired) < 0.001) {
                return;
            }
        }

        playersMaxHealthWorld.put(playerUuid, worldName);

        if (attr == null) {
            return;
        }

        // 使用AttributeModifier应用世界最大生命值，不修改基础生命值
        // worldBonus 已按当前基础生命值算好（兼容 base_max_health 配置）
        HealthModifierUtil.applyWorldMaxBonus(attr, worldBonus);
        plugin.updateHealthScale(player);
    }

    /**
     * 处理玩家离开最大生命值世界
     */
    private void handleLeaveMaxHealthWorld(Player player, AttributeInstance attr) {
        if (attr == null) {
            return;
        }
        // 只移除世界最大生命值modifier，不影响其他插件的基础生命值
        HealthModifierUtil.clearWorldMaxBonus(attr);
        plugin.updateHealthScale(player);

        if (!PeachIntegrationAPI.isPeachBonusSuppressed(player.getUniqueId())
                        && plugin.getConfig().getBoolean("world_integration.restore_full_health_on_exit", true)) {
            player.setHealth(attr.getValue());
        }
    }
}
