package cn.fivecats.worldstage.play;

import cn.fivecats.worldstage.*;
import io.papermc.paper.event.player.PlayerInventorySlotChangeEvent;
import io.papermc.paper.event.player.PlayerTradeEvent;
import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.enchantments.EnchantmentOffer;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.enchantment.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.event.world.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;

public final class PlayModule implements Listener {
  private static final MiniMessage MM = MiniMessage.miniMessage();
  static final UUID GLOBAL = new UUID(0, 0);
  final WorldStagePlugin host;
  PlayConfig cfg;
  private final Screens screens;
  private final Expeditions expeditions;
  final Honors honors;
  private final NamespacedKey grandfather, lastWorldStage, lastSeason, buffUntil, cosmetic;
  private TradeDisplay tradeDisplay;
  private final Map<UUID, Long> blockedTips = new HashMap<>(), dangerTips = new HashMap<>();
  private final Map<UUID, Integer> personal = new HashMap<>();
  private final Set<String> claimedMilestones = new HashSet<>(),
      pendingMilestones = new HashSet<>();
  private final Set<BukkitTask> announcements = new HashSet<>();
  private BukkitTask pulse;
  private long generation, lastNoticeHour = -1;
  private long lastMinute = -1, bloodUntil = 0;
  private boolean ended = false;
  private long knownSeason = -1;

  public PlayModule(WorldStagePlugin host) {
    this.host = host;
    screens = new Screens(this);
    expeditions = new Expeditions(this);
    honors = new Honors(this);
    grandfather = new NamespacedKey(host, "rollback_stage");
    lastWorldStage = new NamespacedKey(host, "last_world_stage");
    lastSeason = new NamespacedKey(host, "last_season");
    buffUntil = new NamespacedKey(host, "xp_buff_until");
    cosmetic = new NamespacedKey(host, "ceremonial_firework");
  }

  public Runnable prepare() throws Exception {
    PlayConfig loaded = new PlayConfig(host);
    return () -> {
      cfg = loaded;
      screens.reset();
    };
  }

  public void reload() throws Exception {
    prepare().run();
  }

  public void start() {
    honors.start();
    expeditions.start();
    tradeDisplay = TradeDisplay.install(this);
    pulse = Bukkit.getScheduler().runTaskTimer(host, this::tick, 1, 20);
  }

  public void stop() {
    if (tradeDisplay != null) tradeDisplay.close();
    if (pulse != null) pulse.cancel();
    cancelAnnouncements();
    screens.reset();
    personal.clear();
    dangerTips.clear();
    blockedTips.clear();
  }

  public void reloadAfterRestore() {
    generation++;
    cancelAnnouncements();
    screens.reset();
    expeditions.reset();
    claimedMilestones.clear();
    pendingMilestones.clear();
    honors.discovery.clear();
    honors.winners = Map.of();
    personal.clear();
    ended = false;
    bloodUntil = 0;
    knownSeason = -1;
    lastMinute = System.currentTimeMillis() / 60000;
  }

  private void cancelAnnouncements() {
    announcements.forEach(BukkitTask::cancel);
    announcements.clear();
  }

  boolean active(Player p) {
    return host.controls(p.getWorld());
  }

  private boolean bypass(Player p) {
    return p != null && p.getGameMode() == GameMode.CREATIVE;
  }

  boolean channel(String name) {
    return cfg.channels.contains(name);
  }

  public boolean allowed(int stage, ItemStack item) {
    return cfg.requiredStage(item) <= stage;
  }

  public boolean allowed(Player p, ItemStack item) {
    return !active(p) || bypass(p) || allowed(host.personal(p).number(), item);
  }

  private boolean usable(Player p, ItemStack item) {
    if (allowed(p, item)) return true;
    if (cfg.rollback != PlayConfig.Rollback.KEEP || item == null) return false;
    if (!Objects.equals(
        item.getPersistentDataContainer().get(lastSeason, PersistentDataType.LONG),
        host.state().season())) return false;
    Integer cap = item.getPersistentDataContainer().get(grandfather, PersistentDataType.INTEGER);
    return cap != null && cap >= cfg.requiredStage(item);
  }

  private int level(Player p) {
    return p == null ? host.stage() : host.personal(p).number();
  }

  static Component format(String template, Map<String, String> vars) {
    for (var e : vars.entrySet()) template = template.replace("{" + e.getKey() + "}", e.getValue());
    return MM.deserialize(template);
  }

  static String num(double n) {
    return String.format(Locale.ROOT, n == Math.rint(n) ? "%.0f" : "%.1f", n);
  }

  static String duration(long sec) {
    if (sec < 0) return "—";
    long d = sec / 86400, h = (sec % 86400) / 3600, m = (sec % 3600) / 60;
    return d > 0 ? d + "天" + h + "小时" : h > 0 ? h + "小时" + m + "分" : m + "分" + sec % 60 + "秒";
  }

  Map<String, String> vars(Player p) {
    var st = host.current();
    Map<String, String> v = new HashMap<>();
    v.put("stage", st.name());
    v.put("stage_id", st.id());
    v.put("description", st.description());
    v.put("cap", "" + st.cap());
    v.put("percent", num(host.percent()));
    v.put(
        "clock",
        host.paused()
            ? "已暂停"
            : host.noticeSeconds() >= 0
                ? "推进倒计时 " + duration(host.noticeSeconds())
                : "兜底 " + duration(host.fallbackSeconds()));
    if (p != null) {
      v.put("player", p.getName());
      v.put("personal", host.personal(p).name());
    }
    return v;
  }

  void notice(String key, Player p, Map<String, String> extra) {
    PlayConfig.Note note = cfg.notes.get(key);
    if (note == null) return;
    Map<String, String> v = vars(p);
    v.putAll(extra);
    Component message = format(note.text(), v);
    Collection<? extends Player> targets =
        note.audience() == PlayConfig.Audience.PLAYER
            ? (p == null ? List.of() : List.of(p))
            : Bukkit.getOnlinePlayers();
    for (Player target : targets) {
      if (note.audience() != PlayConfig.Audience.PLAYER && !active(target)) continue;
      if (note.audience() == PlayConfig.Audience.ADMIN && !target.hasPermission("worldstage.admin"))
        continue;
      for (var channel : note.channels())
        switch (channel) {
          case CHAT -> target.sendMessage(message);
          case ACTIONBAR -> target.sendActionBar(message);
          case TITLE -> target.showTitle(Title.title(message, format(note.subtitle(), v)));
          case SOUND -> {
            if (!note.sound().isBlank())
              target.playSound(target.getLocation(), note.sound(), 1f, 1f);
          }
        }
    }
  }

  void tip(Player p, String key) {
    if (p == null) return;
    long now = System.currentTimeMillis();
    if (now < blockedTips.getOrDefault(p.getUniqueId(), 0L)) return;
    blockedTips.put(p.getUniqueId(), now + cfg.messageCooldown);
    notice(key, p, Map.of());
  }

  void commands(List<String> commands, Player p) {
    for (String cmd : commands) {
      String line = cmd.replace("{stage_id}", host.current().id());
      if (p != null)
        line = line.replace("{player}", p.getName()).replace("{uuid}", p.getUniqueId().toString());
      if (line.startsWith("/")) line = line.substring(1);
      Bukkit.dispatchCommand(Bukkit.getConsoleSender(), line);
    }
  }

  private void updatePersonal(Player p) {
    if (!active(p)) return;
    int now = host.personal(p).number();
    Integer prev = personal.put(p.getUniqueId(), now);
    if (prev != null && prev != now) {
      new PersonalStageChangeEvent(p, prev, now).callEvent();
      notice("personal", p, Map.of());
      commands(cfg.personalCommands, p);
    }
  }

  private void unequip(Player p) {
    if (cfg.equipment == PlayConfig.Equipment.CANCEL_ATTACK || !channel("equipment") || bypass(p))
      return;
    var inv = p.getInventory();
    for (EquipmentSlot slot :
        List.of(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)) {
      var item = inv.getItem(slot);
      if (usable(p, item)) continue;
      int empty = inv.firstEmpty();
      if (empty < 0 || empty >= 36) {
        tip(p, "locked");
        continue;
      }
      inv.setItem(slot, null);
      inv.setItem(empty, item);
      tip(p, "locked");
    }
  }

  public List<String> giftCommands() {
    return cfg.ritual ? List.copyOf(cfg.gifts) : List.of();
  }

  public void changed(int oldStage, int newStage, boolean reset) {
    cancelAnnouncements();
    if (reset) {
      claimedMilestones.clear();
      pendingMilestones.clear();
      ended = false;
      bloodUntil = 0;
    }
    boolean shared = cfg.notes.get("ritual").audience() != PlayConfig.Audience.PLAYER;
    if (shared && cfg.ritual && newStage > oldStage) notice("ritual", null, Map.of());
    Bukkit.getOnlinePlayers().stream()
        .filter(this::active)
        .forEach(
            p -> {
              if (newStage < oldStage && !reset) rollback(p, oldStage, newStage);
              rememberWorld(p);
              updatePersonal(p);
              if (cfg.ritual && newStage > oldStage) {
                if (!shared) notice("ritual", p, Map.of());
                cfg.ritualEffects.forEach(p::addPotionEffect);
                if (cfg.lightning) p.getWorld().strikeLightningEffect(p.getLocation());
                if (cfg.buffSeconds > 0)
                  p.getPersistentDataContainer()
                      .set(
                          buffUntil,
                          PersistentDataType.LONG,
                          System.currentTimeMillis() + cfg.buffSeconds * 1000L);
                if (cfg.firework)
                  p.getWorld()
                      .spawn(
                          p.getEyeLocation().add(0, 1, 0),
                          Firework.class,
                          f -> {
                            f.getPersistentDataContainer()
                                .set(cosmetic, PersistentDataType.BYTE, (byte) 1);
                            var meta = f.getFireworkMeta();
                            meta.addEffect(
                                FireworkEffect.builder()
                                    .withColor(Color.YELLOW)
                                    .withFade(Color.AQUA)
                                    .trail(true)
                                    .build());
                            meta.setPower(1);
                            f.setFireworkMeta(meta);
                          });
                if (!cfg.gifts.isEmpty())
                  host.reward(
                      "ritual-gifts:" + host.entryToken(), p.getUniqueId(), p.getName(), cfg.gifts);
              }
            });
    if (cfg.ritual && newStage > oldStage) {
      for (int i = 0; i < cfg.announcements.size(); i++) {
        String line = cfg.announcements.get(i);
        var task =
            Bukkit.getScheduler()
                .runTaskLater(
                    host,
                    () ->
                        Bukkit.getOnlinePlayers().stream()
                            .filter(this::active)
                            .forEach(p -> p.sendMessage(format(line, vars(p)))),
                    1L + i * (long) cfg.scrollTicks);
        announcements.add(task);
      }
    }
  }

  private void rollback(Player p, int oldStage, int newStage) {
    if (cfg.rollback == PlayConfig.Rollback.DISABLE || bypass(p)) return;
    rollbackInventory(p, p.getInventory(), oldStage, newStage);
    rollbackInventory(p, p.getEnderChest(), oldStage, newStage);
  }

  private void rollbackInventory(Player p, Inventory inv, int oldStage, int newStage) {
    for (int i = 0; i < inv.getSize(); i++) {
      ItemStack item = inv.getItem(i);
      int req = cfg.requiredStage(item);
      if (item == null || req <= newStage || req > oldStage) continue;
      if (cfg.rollback == PlayConfig.Rollback.KEEP) {
        item.editPersistentDataContainer(
            data -> {
              data.set(grandfather, PersistentDataType.INTEGER, req);
              data.set(lastSeason, PersistentDataType.LONG, host.state().season());
            });
        inv.setItem(i, item);
      } else {
        boolean armor = inv instanceof PlayerInventory && i >= 36 && i <= 39;
        int capacity = 0;
        int storage = inv.getStorageContents().length,
            stackLimit = cfg.replacement.getMaxStackSize();
        for (int j = 0; j < storage; j++) {
          ItemStack other = inv.getItem(j);
          if (j == i || other == null || other.getType().isAir()) capacity += stackLimit;
          else if (other.isSimilar(new ItemStack(cfg.replacement)))
            capacity += Math.max(0, stackLimit - other.getAmount());
        }
        if (!armor && i >= storage) capacity += stackLimit;
        if (capacity < item.getAmount()) continue;
        int amount = item.getAmount();
        inv.setItem(i, null);
        if (!armor) {
          int first = Math.min(amount, stackLimit);
          inv.setItem(i, new ItemStack(cfg.replacement, first));
          amount -= first;
        }
        while (amount > 0) {
          int part = Math.min(amount, stackLimit);
          inv.addItem(new ItemStack(cfg.replacement, part));
          amount -= part;
        }
      }
    }
  }

  private void rememberWorld(Player p) {
    var data = p.getPersistentDataContainer();
    data.set(lastWorldStage, PersistentDataType.INTEGER, host.stage());
    data.set(lastSeason, PersistentDataType.LONG, host.state().season());
  }

  private void offlineRollback(Player p) {
    var data = p.getPersistentDataContainer();
    int old = data.getOrDefault(lastWorldStage, PersistentDataType.INTEGER, host.stage());
    if (old > host.stage()
        && Objects.equals(data.get(lastSeason, PersistentDataType.LONG), host.state().season()))
      rollback(p, old, host.stage());
    rememberWorld(p);
  }

  public boolean command(CommandSender sender, String[] args) {
    if (args.length == 0) return false;
    String op = args[0].toLowerCase(Locale.ROOT);
    if (op.equals("milestone") && args.length == 3 && sender.hasPermission("worldstage.admin")) {
      Player p = Bukkit.getPlayerExact(args[2]);
      if (p != null && active(p) && cfg.milestonesById.containsKey(args[1])) milestone(p, args[1]);
      else sender.sendMessage("未知玩家或里程碑");
      return true;
    }
    if (!List.of("altar", "codex").contains(op)) return false;
    if (!(sender instanceof Player p)) {
      sender.sendMessage("此命令需要玩家执行。");
      return true;
    }
    if (!p.hasPermission("worldstage.use")) return true;
    if (!active(p)) {
      notice("no-world", p, Map.of());
      return true;
    }
    if (op.equals("altar") && !cfg.remote) {
      notice("no-remote", p, Map.of());
      return true;
    }
    screens.open(p, op.equals("altar"), 0);
    return true;
  }

  @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
  public void interact(PlayerInteractEvent e) {
    if (e.getAction() != Action.RIGHT_CLICK_BLOCK
        || e.getClickedBlock() == null
        || !active(e.getPlayer())) return;
    Block b = e.getClickedBlock();
    Player p = e.getPlayer();
    if (b.getType() == cfg.altar
        && cfg.sites.contains(
            new PlayConfig.Site(b.getWorld().getName(), b.getX(), b.getY(), b.getZ()))) {
      if (!p.hasPermission("worldstage.use")) return;
      e.setCancelled(true);
      if (e.getHand() == EquipmentSlot.HAND) screens.open(p, true, 0);
      return;
    }
    if (!bypass(p)
        && cfg.frameLock
        && b.getType() == Material.END_PORTAL_FRAME
        && e.getMaterial() == Material.ENDER_EYE
        && host.stage() < cfg.end) {
      e.setCancelled(true);
      tip(p, "portal");
    }
  }

  @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
  public void portal(PortalCreateEvent e) {
    if (!host.controls(e.getWorld())
        || e.getReason() == PortalCreateEvent.CreateReason.END_PLATFORM
        || host.stage() >= cfg.nether) return;
    if (e.getEntity() instanceof Player p) {
      if (bypass(p)) return;
      tip(p, "portal");
    }
    e.setCancelled(true);
  }

  @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
  public void travel(PlayerPortalEvent e) {
    Player p = e.getPlayer();
    if (bypass(p) || !host.controls(e.getFrom().getWorld()) && !host.controls(e.getTo().getWorld()))
      return;
    var env = e.getTo().getWorld().getEnvironment();
    if (env == World.Environment.NETHER && host.stage() < cfg.nether
        || env == World.Environment.THE_END && host.stage() < cfg.end) {
      e.setCancelled(true);
      tip(p, "portal");
    }
  }

  @EventHandler
  public void prepareCraft(PrepareItemCraftEvent e) {
    if (channel("crafting")
        && e.getView().getPlayer() instanceof Player p
        && !allowed(p, e.getInventory().getResult())) e.getInventory().setResult(null);
  }

  @EventHandler
  public void prepareSmith(PrepareSmithingEvent e) {
    if (channel("smithing")
        && e.getView().getPlayer() instanceof Player p
        && !allowed(p, e.getResult())) e.setResult(null);
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void automatic(CrafterCraftEvent e) {
    if (channel("crafting")
        && host.controls(e.getBlock().getWorld())
        && !allowed(host.stage(), e.getResult())) e.setCancelled(true);
  }

  private boolean blockEquip(Player p) {
    return cfg.equipment == PlayConfig.Equipment.BLOCK_EQUIP
        && channel("equipment")
        && active(p)
        && !bypass(p);
  }

  private boolean wornSlot(EquipmentSlot slot) {
    return slot == EquipmentSlot.HEAD
        || slot == EquipmentSlot.CHEST
        || slot == EquipmentSlot.LEGS
        || slot == EquipmentSlot.FEET;
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void equip(io.papermc.paper.event.player.PlayerSwapWithEquipmentSlotEvent e) {
    if (blockEquip(e.getPlayer())
        && wornSlot(e.getSlot())
        && !usable(e.getPlayer(), e.getItemInHand())) {
      e.setCancelled(true);
      tip(e.getPlayer(), "locked");
    }
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void dispense(BlockDispenseArmorEvent e) {
    if (e.getTargetEntity() instanceof Player p && blockEquip(p) && !usable(p, e.getItem())) {
      e.setCancelled(true);
      tip(p, "locked");
    }
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void clicks(InventoryClickEvent e) {
    if (!(e.getWhoClicked() instanceof Player p)) return;
    if (screens.click(e, p)) return;
    if (blockEquip(p)) {
      ItemStack incoming = e.getCursor();
      if (e.getHotbarButton() >= 0) incoming = p.getInventory().getItem(e.getHotbarButton());
      else if (e.getClick() == ClickType.SWAP_OFFHAND)
        incoming = p.getInventory().getItemInOffHand();
      boolean armorSlot = e.getSlotType() == InventoryType.SlotType.ARMOR && !usable(p, incoming);
      ItemStack moved = e.getCurrentItem();
      boolean shift =
          e.isShiftClick()
              && e.getView().getType() == InventoryType.CRAFTING
              && moved != null
              && wornSlot(moved.getType().getEquipmentSlot())
              && !usable(p, moved);
      if (armorSlot || shift) {
        e.setCancelled(true);
        tip(p, "locked");
        return;
      }
    }
    if (!active(p) || bypass(p) || e.getSlotType() != InventoryType.SlotType.RESULT) return;
    String channel =
        switch (e.getView().getType()) {
          case CRAFTING, WORKBENCH -> "crafting";
          case SMITHING -> "smithing";
          case STONECUTTER -> "stonecutting";
          case FURNACE, BLAST_FURNACE, SMOKER -> "smelting";
          default -> "";
        };
    if (channel(channel) && !allowed(p, e.getCurrentItem())) {
      e.setCancelled(true);
      tip(p, "locked");
      return;
    }
    if (e.getView() instanceof AnvilView av && !anvilAllowed(p, av)) {
      e.setCancelled(true);
      tip(p, "locked");
    }
    if (e.getView().getType() == InventoryType.GRINDSTONE
        && !PlayConfig.at(cfg.grind, level(p), true)) {
      e.setCancelled(true);
      tip(p, "locked");
    }
  }

  @EventHandler
  public void menuClose(InventoryCloseEvent e) {
    if (tradeDisplay != null && e.getPlayer() instanceof Player p) tradeDisplay.clear(p);
  }

  @EventHandler
  public void drag(InventoryDragEvent e) {
    if (e.getView().getTopInventory().getHolder() instanceof Screens.Menu) {
      e.setCancelled(true);
      return;
    }
    if (e.getWhoClicked() instanceof Player p
        && blockEquip(p)
        && !usable(p, e.getOldCursor())
        && e.getRawSlots().stream()
            .anyMatch(i -> e.getView().getSlotType(i) == InventoryType.SlotType.ARMOR)) {
      e.setCancelled(true);
      tip(p, "locked");
    }
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void trade(PlayerTradeEvent e) {
    String channel = e.getVillager() instanceof WanderingTrader ? "wandering-traders" : "villagers";
    if (channel(channel) && !allowed(e.getPlayer(), e.getTrade().getResult())) {
      e.setCancelled(true);
      tip(e.getPlayer(), "locked");
    }
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void loot(LootGenerateEvent e) {
    if (!host.controls(e.getWorld()) || !channel("loot")) return;
    Player p = e.getEntity() instanceof Player opener ? opener : null;
    if (bypass(p)) return;
    if (e.getLoot().removeIf(i -> !allowed(level(p), i))) tip(p, "locked");
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void fish(PlayerFishEvent e) {
    if (e.getState() == PlayerFishEvent.State.CAUGHT_FISH
        && e.getCaught() instanceof Item caught
        && channel("fishing")
        && !allowed(e.getPlayer(), caught.getItemStack())) {
      e.setCancelled(true);
      caught.remove();
      tip(e.getPlayer(), "locked");
    }
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void smelt(FurnaceSmeltEvent e) {
    if (channel("smelting")
        && host.controls(e.getBlock().getWorld())
        && !allowed(host.stage(), e.getResult())) e.setCancelled(true);
  }

  @EventHandler(priority = EventPriority.HIGH)
  public void naturalBreak(io.papermc.paper.event.block.BlockBreakBlockEvent e) {
    if (channel("block-drops") && host.controls(e.getBlock().getWorld()))
      e.getDrops().removeIf(item -> !allowed(host.stage(), item));
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void blockDrop(BlockDropItemEvent e) {
    Player p = e.getPlayer();
    if (channel("block-drops")
        && active(p)
        && !bypass(p)
        && e.getItems().removeIf(drop -> !allowed(p, drop.getItemStack()))) tip(p, "locked");
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void death(EntityDeathEvent e) {
    if (e.getEntity() instanceof Player || !host.controls(e.getEntity().getWorld())) return;
    RegionEvents.addDrops(this, e.getEntity(), e.getDrops());
    if (bloodActive(e.getEntity().getWorld()) && e.getEntity() instanceof Monster)
      scaleDrops(e.getDrops(), cfg.bloodDrops);
    if (!channel("mob-drops")) return;
    Player p = e.getEntity().getKiller();
    if (bypass(p)) return;
    if (e.getDrops().removeIf(i -> !allowed(level(p), i))) tip(p, "locked");
  }

  private void scaleDrops(List<ItemStack> drops, double multiplier) {
    for (var iter = drops.listIterator(); iter.hasNext(); ) {
      ItemStack item = iter.next();
      double scaled = item.getAmount() * multiplier;
      int amount = (int) Math.floor(scaled);
      if (ThreadLocalRandom.current().nextDouble() < scaled - amount) amount++;
      if (amount == 0) {
        iter.remove();
        continue;
      }
      int max = Math.max(1, item.getMaxStackSize());
      item.setAmount(Math.min(max, amount));
      amount -= item.getAmount();
      while (amount > 0) {
        ItemStack more = item.clone();
        more.setAmount(Math.min(max, amount));
        iter.add(more);
        amount -= more.getAmount();
      }
    }
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void damage(EntityDamageByEntityEvent e) {
    if (!host.controls(e.getEntity().getWorld())) return;
    if (e.getDamager() instanceof Firework fw && fw.getPersistentDataContainer().has(cosmetic)) {
      e.setCancelled(true);
      return;
    }
    Entity source = e.getDamager();
    if (source instanceof Projectile proj && proj.getShooter() instanceof Entity shooter)
      source = shooter;
    if (source instanceof Monster) {
      double multiplier = bloodActive(source.getWorld()) ? cfg.bloodDamage : 1.0;
      if (RegionEvents.corrupted(this, source.getLocation())) multiplier *= cfg.regions.damage();
      if (multiplier != 1) e.setDamage(e.getDamage() * multiplier);
    }
    if (!(source instanceof Player p) || !channel("equipment") || bypass(p)) return;
    var inv = p.getInventory();
    boolean illegal = Arrays.stream(inv.getArmorContents()).anyMatch(i -> !usable(p, i));
    if (e.getDamager() instanceof AbstractArrow arrow)
      illegal |= !usable(p, arrow.getWeapon()) || !usable(p, arrow.getItemStack());
    else if (e.getDamager() instanceof Player) illegal |= !usable(p, inv.getItemInMainHand());
    if (illegal) {
      e.setCancelled(true);
      tip(p, "locked");
    }
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void shoot(EntityShootBowEvent e) {
    if (channel("equipment")
        && e.getEntity() instanceof Player p
        && active(p)
        && (!usable(p, e.getBow()) || !usable(p, e.getConsumable()))) {
      e.setCancelled(true);
      tip(p, "locked");
    }
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void exp(PlayerExpChangeEvent e) {
    Player p = e.getPlayer();
    if (!active(p) || e.getAmount() <= 0) return;
    double mult = experienceMultiplier(p);
    int amount = (int) Math.min(Integer.MAX_VALUE, Math.round(e.getAmount() * mult));
    if (cfg.xpCap && !host.externalLevel() && !bypass(p)) {
      int cap = host.current().cap();
      long maximum =
          cap <= 16
              ? (long) cap * cap + 6L * cap
              : cap <= 31
                  ? Math.round(2.5 * cap * cap - 40.5 * cap + 360)
                  : Math.round(4.5 * cap * cap - 162.5 * cap + 2220);
      amount =
          p.getLevel() >= cap
              ? 0
              : (int) Math.min(amount, Math.max(0L, maximum - p.calculateTotalExperiencePoints()));
    }
    e.setAmount(amount);
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void offers(PrepareItemEnchantEvent e) {
    Player p = e.getEnchanter();
    if (!active(p) || bypass(p)) return;
    int cap = PlayConfig.at(cfg.enchants, level(p), 0);
    if (cap == 0) {
      e.setCancelled(true);
      tip(p, "locked");
      return;
    }
    for (EnchantmentOffer o : e.getOffers())
      if (o != null && o.getEnchantmentLevel() > cap) o.setEnchantmentLevel(cap);
  }

  @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
  public void enchant(EnchantItemEvent e) {
    Player p = e.getEnchanter();
    if (!active(p) || bypass(p)) return;
    int cap = PlayConfig.at(cfg.enchants, level(p), 0);
    if (cap == 0) {
      e.setCancelled(true);
      tip(p, "locked");
    } else e.getEnchantsToAdd().replaceAll((k, v) -> Math.min(cap, v));
  }

  private boolean anvilAllowed(Player p, AnvilView av) {
    int max = PlayConfig.at(cfg.anvils, level(p), 0);
    return max > 0 && av.getRepairCost() <= max;
  }

  @EventHandler
  public void anvil(PrepareAnvilEvent e) {
    if (!(e.getView().getPlayer() instanceof Player p) || !active(p) || bypass(p)) return;
    int max = PlayConfig.at(cfg.anvils, level(p), 0);
    int limit = max == Integer.MAX_VALUE ? Integer.MAX_VALUE : max + 1;
    if (limit != e.getView().getMaximumRepairCost()) e.getView().setMaximumRepairCost(limit);
    if (!anvilAllowed(p, e.getView())) e.setResult(null);
  }

  @EventHandler
  public void grind(PrepareGrindstoneEvent e) {
    if (e.getView().getPlayer() instanceof Player p
        && active(p)
        && !bypass(p)
        && !PlayConfig.at(cfg.grind, level(p), true)) e.setResult(null);
  }

  @EventHandler
  public void slot(PlayerInventorySlotChangeEvent e) {
    Player p = e.getPlayer();
    if (!active(p) || bypass(p)) return;
    var list = cfg.milestones.get(e.getNewItemStack().getType());
    if (list == null) return;
    for (var ms : list) milestone(p, ms.id());
  }

  public void milestone(Player p, String id) {
    var ms = cfg.milestonesById.get(id);
    if (ms == null || !active(p) || claimedMilestones.contains(id) || !pendingMilestones.add(id))
      return;
    long season = host.state().season(), version = generation;
    honors.claim(
        p,
        id,
        won -> {
          pendingMilestones.remove(id);
          if (season != host.state().season() || version != generation) return;
          if (!won) {
            if (honors.winners.containsKey(id)) claimedMilestones.add(id);
            return;
          }
          claimedMilestones.add(id);
          new MilestoneEvent(p, id).callEvent();
          notice("milestone", p, Map.of("id", ms.name()));
          commands(ms.commands(), p);
        });
  }

  @EventHandler
  public void join(PlayerJoinEvent e) {
    Player p = e.getPlayer();
    if (!active(p)) return;
    offlineRollback(p);
    updatePersonal(p);
    if (!p.hasPlayedBefore()) notice("brief", p, Map.of());
  }

  @EventHandler
  public void quit(PlayerQuitEvent e) {
    Player p = e.getPlayer();
    if (tradeDisplay != null) tradeDisplay.clear(p);
    screens.leave(p);
    personal.remove(p.getUniqueId());
    dangerTips.remove(p.getUniqueId());
    blockedTips.remove(p.getUniqueId());
  }

  @EventHandler
  public void placed(cn.fivecats.worldstage.world.StructureSpawnEvent event) {
    expeditions.placed(event.id(), event.location());
    var c = cfg.expeditions;
    if (!c.meteor() || !event.id().equals(c.meteorSite())) return;
    var rand = ThreadLocalRandom.current();
    var l = event.location();
    int f = c.fuzz();
    var xy =
        Map.of(
            "x",
            String.valueOf(l.getBlockX() + rand.nextInt(-f, f + 1)),
            "z",
            String.valueOf(l.getBlockZ() + rand.nextInt(-f, f + 1)));
    Bukkit.getOnlinePlayers().stream()
        .filter(this::active)
        .forEach(p -> p.sendMessage(format(c.announcement(), xy)));
  }

  @EventHandler(priority = EventPriority.MONITOR)
  public void newChunk(ChunkLoadEvent e) {
    expeditions.chunk(e);
  }

  public long seasonDaysLeft() {
    return cfg.seasonEnd == null
        ? -1
        : Math.max(
            0,
            (long)
                Math.ceil(
                    (cfg.seasonEnd.toEpochMilli() - System.currentTimeMillis()) / 86400000.0));
  }

  public void donationFeedback(
      Player p, String target, int amount, double total, boolean announce) {
    Map<String, String> v = Map.of("target", target, "amount", "" + amount, "total", num(total));
    if (p.isOnline()) {
      notice("donated", p, v);
      if (cfg.particlesDonate > 0)
        p.spawnParticle(
            Particle.HAPPY_VILLAGER, p.getEyeLocation(), cfg.particlesDonate, .4, .4, .4, 0);
    }
    if (announce) notice("large-donation", p, v);
  }

  public void discovered(Player p, String id) {
    honors.discovery.computeIfAbsent(p.getUniqueId(), k -> new HashSet<>()).add(id);
  }

  @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
  public void creature(CreatureSpawnEvent event) {
    if (cfg != null && host.controls(event.getLocation().getWorld()))
      RegionEvents.strengthen(this, event.getEntity());
  }

  public double spawnMultiplier(World world) {
    return bloodActive(world) ? cfg.regions.spawnRate() : 1;
  }

  public double eliteMultiplier(World world) {
    return bloodActive(world) ? cfg.regions.eliteRate() : 1;
  }

  public double experienceMultiplier(Player p) {
    if (!active(p)) return 1;
    double bonus =
        p.getPersistentDataContainer().getOrDefault(buffUntil, PersistentDataType.LONG, 0L)
                > System.currentTimeMillis()
            ? cfg.buffXp
            : 1;
    return bonus * PlayConfig.at(cfg.catchup, Math.max(0, host.stage() - level(p)), 1.0);
  }

  public double spiritDrainMultiplier(Player p) {
    if (!active(p)) return 1;
    return (bloodActive(p.getWorld()) ? cfg.regions.moonSpirit() : 1)
        * (RegionEvents.corrupted(this, p.getLocation()) ? cfg.regions.spirit() : 1);
  }

  private boolean bloodActive(World world) {
    return cfg != null
        && cfg.blood
        && host.controls(world)
        && !world.isDayTime()
        && System.currentTimeMillis() < bloodUntil;
  }

  private void tick() {
    long now = System.currentTimeMillis(), minute = now / 60000;
    if (knownSeason != host.state().season()) {
      honors.load(host.state().season());
      knownSeason = host.state().season();
      claimedMilestones.clear();
      pendingMilestones.clear();
      ended = false;
      bloodUntil = 0;
    }
    if (bloodUntil > 0 && now >= bloodUntil) {
      bloodUntil = 0;
      commands(cfg.regions.end(), null);
    }
    expeditions.tick(now, minute != lastMinute);
    if (minute != lastMinute) {
      lastMinute = minute;
      ZonedDateTime t = Instant.ofEpochMilli(now).atZone(cfg.timezone);
      if (cfg.blood && cfg.bloodCron.matches(t)) {
        commands(cfg.regions.start(), null);
        bloodUntil = now + cfg.bloodDuration * 1000L;
        Bukkit.getOnlinePlayers().stream()
            .filter(this::active)
            .forEach(p -> p.sendMessage(format(cfg.bloodText, vars(p))));
      }
      for (var s : cfg.schedules)
        if ((s.stages().isEmpty() || s.stages().contains(host.stage())) && s.cron().matches(t))
          host.once(
              "schedule-" + s.id() + "-" + minute,
              GLOBAL,
              ok -> {
                if (ok) commands(s.commands(), null);
              });
    }
    if (host.noticeSeconds() >= 0 && !host.paused()) {
      long hour = now / 3600000L;
      if (lastNoticeHour >= 0 && lastNoticeHour != hour) notice("notice-hour", null, Map.of());
      lastNoticeHour = hour;
    } else lastNoticeHour = -1;
    for (var s : cfg.sites) {
      World w = Bukkit.getWorld(s.world());
      if (w != null && host.controls(w) && w.isChunkLoaded(s.x() >> 4, s.z() >> 4)) {
        Block b = w.getBlockAt(s.x(), s.y(), s.z());
        if (cfg.place && b.getType().isAir()) b.setType(cfg.altar, false);
        int particles = host.noticeSeconds() >= 0 ? cfg.particlesNotice : cfg.particlesNormal;
        if (particles > 0 && b.getType() == cfg.altar)
          w.spawnParticle(
              Particle.ENCHANT, b.getLocation().add(.5, 1.2, .5), particles, .4, .4, .4, .05);
      }
    }
    if (!ended
        && cfg.seasonEnd != null
        && host.stage() == host.stages().size()
        && now >= cfg.seasonEnd.toEpochMilli()) {
      ended = true;
      host.once(
          "season-end",
          GLOBAL,
          ok -> {
            if (ok) commands(cfg.seasonCommands, null);
          });
    }
    for (Player p : Bukkit.getOnlinePlayers()) {
      if (!active(p)) {
        screens.leave(p);
        personal.remove(p.getUniqueId());
        continue;
      }
      if (!personal.containsKey(p.getUniqueId())) offlineRollback(p);
      updatePersonal(p);
      unequip(p);
      screens.refresh(p);
      var l = p.getLocation();
      var b = p.getWorld().getWorldBorder();
      var center = b.getCenter();
      double dist =
          Math.max(Math.abs(l.getX() - center.getX()), Math.abs(l.getZ() - center.getZ()));
      if (cfg.corruption && dist >= cfg.corruptFraction * b.getSize() / 2.0)
        cfg.corruptionEffects.forEach(p::addPotionEffect);
      if (cfg.dangerRadius > 0
          && dist >= cfg.dangerRadius
          && host.level(p) < cfg.dangerLevel
          && now >= dangerTips.getOrDefault(p.getUniqueId(), 0L)) {
        dangerTips.put(p.getUniqueId(), now + 1000L * cfg.dangerCooldown);
        notice("danger", p, Map.of());
      }
    }
  }
}
