package cn.fivecats.worldstage.play;

import java.io.File;
import java.time.*;
import java.util.*;
import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

final class PlayConfig {
  enum Equipment {
    CANCEL_ATTACK,
    BLOCK_EQUIP,
    UNEQUIP
  }

  enum Rollback {
    DISABLE,
    KEEP,
    CONVERT
  }

  enum Channel {
    CHAT,
    TITLE,
    ACTIONBAR,
    SOUND
  }

  enum Audience {
    ALL,
    PLAYER,
    ADMIN
  }

  enum BarMode {
    OFF,
    COUNTDOWN,
    PROGRESS
  }

  record Note(
      String text, String subtitle, Audience audience, List<Channel> channels, String sound) {}

  record PdcRule(Map<String, Integer> values) {}

  record Button(
      Material material, String name, List<String> lore, int slot, int amount, String texture) {}

  record Site(String world, int x, int y, int z) {
    static Site parse(String line) {
      String[] p = line.split(",", -1);
      if (p.length != 4 || p[0].isBlank())
        throw new IllegalArgumentException("ui.yml altar.locations: " + line);
      return new Site(
          p[0].trim(),
          Integer.parseInt(p[1].trim()),
          Integer.parseInt(p[2].trim()),
          Integer.parseInt(p[3].trim()));
    }
  }

  record Milestone(String id, String name, List<String> commands) {}

  record Schedule(String id, Cron cron, List<Integer> stages, List<String> commands) {}

  final Map<Material, Integer> items = new EnumMap<>(Material.class);
  final Map<NamespacedKey, PdcRule> pdc = new HashMap<>();
  private final Map<String, Integer> cloudIds = new HashMap<>();
  final boolean cloudItems;
  final int particlesNormal, particlesNotice, particlesDonate, buffSeconds;
  final double buffXp;
  final Set<String> channels = new HashSet<>();
  final Map<String, Note> notes = new HashMap<>();
  final Map<String, Button> buttons = new HashMap<>();
  final Map<Material, List<Milestone>> milestones = new EnumMap<>(Material.class);
  final Map<String, Milestone> milestonesById = new HashMap<>();
  final List<Schedule> schedules = new ArrayList<>();
  final List<PotionEffect> ritualEffects, corruptionEffects;
  final List<String> personalCommands, gifts, announcements, sidebarLines, seasonCommands;
  final NavigableMap<Integer, Integer> enchants, anvils;
  final NavigableMap<Integer, Boolean> grind;
  final NavigableMap<Integer, Double> catchup;
  final Map<Integer, BossBar.Color> stageColors;
  final Set<Site> sites = new HashSet<>();
  final List<Integer> slots;
  final Map<String, String> labels, conditionTypes, archiveTitles;
  final List<String> rewardPreview;
  final int segments;
  final boolean hideTrades,
      xpCap,
      frameLock,
      remote,
      place,
      sidebar,
      ritual,
      firework,
      lightning,
      corruption,
      blood;
  final int nether, end, size, scrollTicks, dangerLevel, dangerCooldown, bloodDuration;
  final long messageCooldown;
  final double dangerRadius, corruptFraction, bloodDamage, bloodDrops;
  final Material replacement, altar;
  final Equipment equipment;
  final Rollback rollback;
  final BarMode bar;
  final BossBar.Color color;
  final String altarTitle, codexTitle, barText, sidebarTitle, bloodText, seasonText;
  final ZoneId timezone;
  final Instant seasonEnd;
  final Cron bloodCron;
  final Expeditions.Config expeditions;
  final RegionEvents.Config regions;

  static YamlConfiguration yaml(JavaPlugin host, String name) throws Exception {
    File file = new File(host.getDataFolder(), name);
    if (!file.exists()) host.saveResource(name, false);
    YamlConfiguration doc = new YamlConfiguration();
    try {
      doc.load(file);
    } catch (Exception ex) {
      throw new IllegalArgumentException(name + ": " + ex.getMessage(), ex);
    }
    return doc;
  }

  PlayConfig(JavaPlugin host) throws Exception {
    YamlConfiguration g = yaml(host, "gameplay.yml"),
        u = yaml(host, "ui.yml"),
        e = yaml(host, "events.yml"),
        m = yaml(host, "messages.yml");
    String fileName = "gameplay.yml";
    try {
      for (String key : section(g, "unlock").getKeys(false)) {
        int level = positive(Integer.parseInt(key), "gameplay.yml unlock." + key);
        for (String spec : g.getStringList("unlock." + key)) expand(spec, level);
      }
      cloudItems = bool(g, "cloud-item-service");
      for (String key : section(g, "channels").getKeys(false))
        if (bool(g, "channels." + key)) channels.add(key);
      hideTrades = bool(g, "hide-locked-trades");
      xpCap = bool(g, "vanilla-xp-cap");
      equipment = Equipment.valueOf(required(g, "equipment-mode"));
      rollback = Rollback.valueOf(required(g, "rollback.mode"));
      replacement = material(required(g, "rollback.replacement"));
      if (!replacement.isItem() || replacement.isAir())
        throw new IllegalArgumentException("gameplay.yml rollback.replacement 需要有效物品");
      messageCooldown = nonnegative(g, "message-cooldown-ms");
      personalCommands = g.getStringList("personal-stage-commands");
      enchants =
          table(g, "enchant-level", v -> positiveOrZero(Integer.parseInt(v), "enchant-level"));
      anvils =
          table(g, "anvil-max-cost", v -> positiveOrZero(Integer.parseInt(v), "anvil-max-cost"));
      grind =
          table(
              g,
              "grindstone",
              v -> {
                if (!v.equals("true") && !v.equals("false"))
                  throw new IllegalArgumentException("grindstone");
                return Boolean.parseBoolean(v);
              });
      nether = positive(g.getInt("portal.nether"), "portal.nether");
      end = positive(g.getInt("portal.end"), "portal.end");
      frameLock = bool(g, "portal.block-frame-activation");
      fileName = "messages.yml";
      for (String key : m.getKeys(false)) {
        ConfigurationSection s = section(m, key);
        notes.put(
            key,
            new Note(
                required(s, "text"),
                s.getString("subtitle", ""),
                Audience.valueOf(required(s, "audience")),
                s.getStringList("channels").stream().map(Channel::valueOf).toList(),
                s.getString("sound", "")));
      }
      for (String key :
          List.of(
              "brief",
              "locked",
              "portal",
              "personal",
              "danger",
              "milestone",
              "ritual",
              "no-remote",
              "no-world"))
        if (!notes.containsKey(key)) throw new IllegalArgumentException("messages.yml 缺少 " + key);
      fileName = "ui.yml";
      size = u.getInt("size");
      if (size < 9 || size > 54 || size % 9 != 0)
        throw new IllegalArgumentException("ui.yml size 需要 9 的倍数，范围 9..54");
      slots = List.copyOf(u.getIntegerList("content-slots"));
      Set<Integer> used = new HashSet<>(slots);
      if (slots.isEmpty()
          || used.size() != slots.size()
          || slots.stream().anyMatch(n -> n < 0 || n >= size))
        throw new IllegalArgumentException("ui.yml content-slots 越界、重复或为空");
      labels = textMap(u, "labels");
      conditionTypes = textMap(u, "condition-types");
      archiveTitles = textMap(u, "archive-titles");
      for (String id : List.of("hall", "history", "discoveries"))
        if (!archiveTitles.containsKey(id))
          throw new IllegalArgumentException("ui.yml archive-titles." + id);
      segments = positive(u.getInt("progress-segments"), "progress-segments");
      if (segments > 40) throw new IllegalArgumentException("ui.yml progress-segments 最多 40");
      rewardPreview = u.getStringList("reward-preview");
      for (String key :
          List.of(
              "stage",
              "condition",
              "record",
              "item",
              "coin",
              "summary",
              "leaders",
              "hall",
              "discoveries",
              "history",
              "previous",
              "switch",
              "next")) {
        ConfigurationSection s = section(u, "buttons." + key);
        int slot = s.getInt("slot", -1);
        if (!Set.of("stage", "condition", "record").contains(key)
            && (slot < 0 || slot >= size || !used.add(slot)))
          throw new IllegalArgumentException("ui.yml buttons." + key + ".slot 越界或重复");
        String texture = s.getString("texture", "");
        if (!texture.isEmpty() && !texture.matches("[0-9a-fA-F]{32,64}"))
          throw new IllegalArgumentException("ui.yml buttons." + key + ".texture 需要原版皮肤哈希");
        Material icon = material(required(s, "material"));
        if (!icon.isItem() || icon.isAir())
          throw new IllegalArgumentException("ui.yml buttons." + key + " 图标不是物品");
        buttons.put(
            key,
            new Button(
                icon,
                required(s, "name"),
                s.getStringList("lore"),
                slot,
                positive(s.getInt("amount", 1), "ui.yml " + key + ".amount"),
                texture));
      }
      particlesNormal = nonnegative(u, "altar.particles.normal");
      particlesNotice = nonnegative(u, "altar.particles.notice");
      particlesDonate = nonnegative(u, "altar.donation-particles");
      if (Math.max(particlesDonate, Math.max(particlesNormal, particlesNotice)) > 128)
        throw new IllegalArgumentException("ui.yml 粒子数量范围 0..128");
      buffSeconds = nonnegative(e, "ritual.xp-duration-seconds");
      buffXp = range(e.getDouble("ritual.xp-multiplier"), 0, 100, "ritual.xp-multiplier");
      remote = bool(u, "altar.remote");
      place = bool(u, "altar.place");
      altar = material(required(u, "altar.material"));
      if (!altar.isBlock() || altar.isAir())
        throw new IllegalArgumentException("ui.yml altar.material 需要非空气方块");
      for (String loc : u.getStringList("altar.locations")) sites.add(Site.parse(loc));
      altarTitle = required(u, "altar.title");
      codexTitle = required(u, "codex.title");
      bar = BarMode.valueOf(required(u, "bossbar.mode"));
      color = BossBar.Color.valueOf(required(u, "bossbar.color"));
      stageColors = table(u, "bossbar.stage-colors", BossBar.Color::valueOf);
      barText = required(u, "bossbar.text");
      sidebar = bool(u, "sidebar.enabled");
      sidebarTitle = required(u, "sidebar.title");
      sidebarLines = u.getStringList("sidebar.lines");
      if (sidebarLines.size() > 15)
        throw new IllegalArgumentException("ui.yml sidebar.lines 最多 15 行");
      dangerRadius = nonnegative(u, "danger.radius");
      dangerLevel = nonnegative(u, "danger.level-below");
      dangerCooldown = positive(u.getInt("danger.cooldown-seconds"), "danger.cooldown-seconds");
      fileName = "events.yml";
      ritual = bool(e, "ritual.enabled");
      firework = bool(e, "ritual.firework");
      lightning = bool(e, "ritual.lightning-effect");
      gifts = e.getStringList("ritual.gift-commands");
      announcements = e.getStringList("ritual.announcements");
      scrollTicks = positive(e.getInt("ritual.interval-ticks"), "ritual.interval-ticks");
      ritualEffects = effects(e.getStringList("ritual.effects"));
      corruptionEffects = effects(e.getStringList("corruption.effects"));
      catchup =
          table(
              e,
              "catchup.multiplier",
              v -> range(Double.parseDouble(v), 0, 100, "catchup.multiplier"));
      if (!bool(e, "catchup.enabled")) catchup.clear();
      for (String id : section(e, "milestones").getKeys(false)) {
        ConfigurationSection s = section(e, "milestones." + id);
        if (!bool(s, "enabled")) continue;
        Milestone ms = new Milestone(id, required(s, "title"), s.getStringList("commands"));
        milestonesById.put(id, ms);
        if (s.contains("material"))
          milestones
              .computeIfAbsent(material(required(s, "material")), k -> new ArrayList<>())
              .add(ms);
      }
      regions = new RegionEvents.Config(e);
      expeditions = new Expeditions.Config(e);
      timezone = ZoneId.of(required(e, "timezone"));
      for (String id : section(e, "schedules").getKeys(false)) {
        ConfigurationSection s = section(e, "schedules." + id);
        schedules.add(
            new Schedule(
                id,
                new Cron(required(s, "cron")),
                s.getIntegerList("stages"),
                s.getStringList("commands")));
      }
      corruption = bool(e, "corruption.enabled");
      corruptFraction = range(e.getDouble("corruption.fraction"), 0, 1, "corruption.fraction");
      blood = bool(e, "blood-moon.enabled");
      bloodCron = new Cron(required(e, "blood-moon.cron"));
      bloodDuration =
          positive(e.getInt("blood-moon.duration-seconds"), "blood-moon.duration-seconds");
      bloodDamage = range(e.getDouble("blood-moon.mob-damage"), 0, 100, "blood-moon.mob-damage");
      bloodDrops = range(e.getDouble("blood-moon.drops"), 0, 100, "blood-moon.drops");
      bloodText = required(e, "blood-moon.announcement");
      String date = e.getString("season-end.at", "");
      seasonEnd = date.isBlank() ? null : OffsetDateTime.parse(date).toInstant();
      seasonText = required(e, "season-end.text");
      seasonCommands = e.getStringList("season-end.commands");
    } catch (RuntimeException ex) {
      throw annotate(new File(host.getDataFolder(), fileName), ex);
    }
  }

  private static IllegalArgumentException annotate(File file, RuntimeException problem) {
    String why = Objects.toString(problem.getMessage(), problem.getClass().getSimpleName());
    // Match a single scalar/key referenced by the validator. Ambiguous or absent keys retain their
    // config path.
    try {
      List<String> lines = java.nio.file.Files.readAllLines(file.toPath());
      String[] words = why.split("[^a-zA-Z0-9_:#-]+");
      for (int k = words.length - 1; k >= 0; k--) {
        String token = words[k];
        if (token.length() < 3 || token.equals("yml")) continue;
        var match =
            java.util.regex.Pattern.compile(
                "(?<![A-Za-z0-9_-])" + java.util.regex.Pattern.quote(token) + "(?![A-Za-z0-9_-])");
        int found = -1;
        for (int i = 0; i < lines.size(); i++) {
          String l = lines.get(i).strip();
          if (l.startsWith("#")) continue;
          if (match.matcher(l).find()) {
            if (found >= 0) {
              found = -2;
              break;
            }
            found = i;
          }
        }
        if (found >= 0)
          return new IllegalArgumentException(
              file.getName() + ":" + (found + 1) + " " + why, problem);
      }
    } catch (java.io.IOException ignored) {
    }
    return new IllegalArgumentException(file.getName() + " " + why, problem);
  }

  int requiredStage(ItemStack item) {
    if (item == null || item.getType().isAir()) return 1;
    int n = items.getOrDefault(item.getType(), 1);
    if (cloudItems && !cloudIds.isEmpty()) {
      var service = Bukkit.getServicesManager().load(CustomItemResolver.class);
      if (service != null) {
        String key = service.id(item);
        if (key != null) n = Math.max(n, cloudIds.getOrDefault(key, 1));
      }
    }
    if (!pdc.isEmpty() && item.hasItemMeta()) {
      var data = item.getPersistentDataContainer();
      for (var key : data.getKeys()) {
        PdcRule rule = pdc.get(key);
        if (rule == null) continue;
        n = Math.max(n, rule.values.getOrDefault(null, 1));
        if (data.has(key, PersistentDataType.STRING))
          n = Math.max(n, rule.values.getOrDefault(data.get(key, PersistentDataType.STRING), 1));
      }
    }
    return n;
  }

  private void expand(String spec, int level) {
    if (spec.startsWith("cloud:")) {
      String id = spec.substring(6);
      if (id.isBlank() || cloudIds.putIfAbsent(id, level) != null)
        throw new IllegalArgumentException("gameplay.yml 非法或重复 Cloud ID " + spec);
      return;
    }
    if (spec.startsWith("pdc:")) {
      String[] parts = spec.substring(4).split("=", 2);
      NamespacedKey key = NamespacedKey.fromString(parts[0]);
      if (key == null) throw new IllegalArgumentException("gameplay.yml unlock PDC " + spec);
      var rule = pdc.computeIfAbsent(key, k -> new PdcRule(new HashMap<>()));
      String match = parts.length == 1 ? null : parts[1];
      if (rule.values.putIfAbsent(match, level) != null)
        throw new IllegalArgumentException("gameplay.yml 重复 PDC 条目 " + spec);
      return;
    }
    Set<Material> values = EnumSet.noneOf(Material.class);
    if (spec.startsWith("#")) {
      NamespacedKey key = NamespacedKey.fromString(spec.substring(1));
      Tag<Material> tag =
          key == null ? null : Bukkit.getTag(Tag.REGISTRY_ITEMS, key, Material.class);
      if (tag != null) values.addAll(tag.getValues());
    } else if (spec.contains("*")) {
      String token = spec.replace("*", "").toUpperCase(Locale.ROOT);
      for (Material m : Material.values())
        if (!m.isLegacy()
            && m.isItem()
            && (spec.startsWith("*") ? m.name().endsWith(token) : m.name().startsWith(token)))
          values.add(m);
    } else values.add(material(spec));
    if (values.isEmpty()) throw new IllegalArgumentException("gameplay.yml unlock 没有匹配物品 " + spec);
    for (Material mat : values) {
      Integer old = items.putIfAbsent(mat, level);
      if (old != null && old != level)
        throw new IllegalArgumentException(
            "gameplay.yml unlock " + mat + " 重复出现在 " + old + " 和 " + level);
    }
  }

  private static Map<String, String> textMap(ConfigurationSection root, String key) {
    ConfigurationSection s = section(root, key);
    Map<String, String> values = new HashMap<>();
    for (String k : s.getKeys(false)) values.put(k, required(s, k));
    return Map.copyOf(values);
  }

  static String required(ConfigurationSection s, String key) {
    String v = s.getString(key);
    if (v == null || v.isBlank())
      throw new IllegalArgumentException(s.getCurrentPath() + " 缺少 " + key);
    return v;
  }

  static boolean bool(ConfigurationSection s, String key) {
    if (!s.isBoolean(key)) throw new IllegalArgumentException("需要布尔值 " + key);
    return s.getBoolean(key);
  }

  static ConfigurationSection section(ConfigurationSection s, String key) {
    ConfigurationSection v = s.getConfigurationSection(key);
    if (v == null) throw new IllegalArgumentException("缺少配置段 " + key);
    return v;
  }

  static Material material(String v) {
    Material m = Material.matchMaterial(v);
    if (m == null || m.isLegacy()) throw new IllegalArgumentException("未知材质 " + v);
    return m;
  }

  static int positive(int v, String field) {
    if (v < 1) throw new IllegalArgumentException(field + " 须大于零");
    return v;
  }

  static int positiveOrZero(int v, String field) {
    if (v < 0) throw new IllegalArgumentException(field + " 不得小于零");
    return v;
  }

  static int nonnegative(ConfigurationSection s, String key) {
    if (!s.isInt(key)) throw new IllegalArgumentException(key + " 需要整数");
    return positiveOrZero(s.getInt(key), key);
  }

  static double range(double v, double lo, double hi, String field) {
    if (!Double.isFinite(v) || v < lo || v > hi)
      throw new IllegalArgumentException(field + " 不在范围内");
    return v;
  }

  private static <T> NavigableMap<Integer, T> table(
      ConfigurationSection c, String path, java.util.function.Function<String, T> parse) {
    TreeMap<Integer, T> m = new TreeMap<>();
    ConfigurationSection s = section(c, path);
    for (String key : s.getKeys(false))
      m.put(positiveOrZero(Integer.parseInt(key), path), parse.apply(required(s, key)));
    return m;
  }

  static <T> T at(NavigableMap<Integer, T> m, int i, T fallback) {
    var e = m.floorEntry(i);
    return e == null ? fallback : e.getValue();
  }

  private static List<PotionEffect> effects(List<String> list) {
    List<PotionEffect> out = new ArrayList<>();
    for (String line : list) {
      String[] a = line.split(",");
      if (a.length != 3) throw new IllegalArgumentException("药水格式 " + line);
      var key = NamespacedKey.fromString(a[0]);
      PotionEffectType type = key == null ? null : Registry.MOB_EFFECT.get(key);
      if (type == null) throw new IllegalArgumentException("未知药水效果 " + line);
      out.add(
          new PotionEffect(
              type,
              Math.multiplyExact(positive(Integer.parseInt(a[1]), line), 20),
              positiveOrZero(Integer.parseInt(a[2]), line),
              true,
              false));
    }
    return List.copyOf(out);
  }
}
