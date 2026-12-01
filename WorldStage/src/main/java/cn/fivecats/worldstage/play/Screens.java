package cn.fivecats.worldstage.play;

import cn.fivecats.worldstage.Stage;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.scoreboard.*;

final class Screens {
  static final class Menu implements InventoryHolder {
    final boolean altar;
    final String section;
    final int page;
    final Inventory inventory;

    Menu(String section, int page, int size, Component title) {
      this.section = section;
      this.altar = section.equals("altar");
      this.page = page;
      inventory = Bukkit.createInventory(this, size, title);
    }

    @Override
    public Inventory getInventory() {
      return inventory;
    }
  }

  private record Board(Scoreboard original, Scoreboard assigned, Objective objective) {}

  private final PlayModule play;
  private final Map<UUID, BossBar> bars = new HashMap<>(), seasonBars = new HashMap<>();
  private final Map<UUID, Board> boards = new HashMap<>();

  Screens(PlayModule play) {
    this.play = play;
  }

  void reset() {
    for (Player p : Bukkit.getOnlinePlayers()) {
      leave(p);
      if (p.getOpenInventory().getTopInventory().getHolder() instanceof Menu) p.closeInventory();
    }
  }

  void leave(Player p) {
    UUID id = p.getUniqueId();
    play.honors.discovery.remove(id);
    removeBar(p, bars);
    removeBar(p, seasonBars);
    var board = boards.remove(id);
    if (board != null && p.getScoreboard() == board.assigned) p.setScoreboard(board.original);
  }

  private void removeBar(Player p, Map<UUID, BossBar> store) {
    BossBar b = store.remove(p.getUniqueId());
    if (b != null) p.hideBossBar(b);
  }

  private void bar(
      Player p, Map<UUID, BossBar> store, Component name, float pct, BossBar.Color color) {
    BossBar b = store.get(p.getUniqueId());
    float clamped = Math.max(0, Math.min(1, pct));
    if (b == null) {
      b = BossBar.bossBar(name, clamped, color, BossBar.Overlay.PROGRESS);
      store.put(p.getUniqueId(), b);
      p.showBossBar(b);
    } else {
      b.name(name);
      b.progress(clamped);
      b.color(color);
    }
  }

  void refresh(Player p) {
    PlayConfig c = play.cfg;
    var v = play.vars(p);
    if (c.bar != PlayConfig.BarMode.OFF || play.host.noticeSeconds() >= 0) {
      String text = c.bar == PlayConfig.BarMode.COUNTDOWN ? "{stage} · {clock}" : c.barText;
      float fill = (float) (play.host.percent() / 100.0);
      if (play.host.noticeSeconds() >= 0)
        fill =
            (float)
                (play.host.noticeSeconds()
                    / Math.max(1.0, play.host.current().noticeMillis() / 1000.0));
      bar(
          p,
          bars,
          PlayModule.format(text, v),
          fill,
          c.stageColors.getOrDefault(play.host.stage(), c.color));
    } else removeBar(p, bars);
    if (c.seasonEnd != null && play.host.stage() == play.host.stages().size()) {
      long seconds = c.seasonEnd.getEpochSecond() - Instant.now().getEpochSecond();
      v.put("remaining", PlayModule.duration(Math.max(0, seconds)));
      bar(p, seasonBars, PlayModule.format(c.seasonText, v), 1, BossBar.Color.RED);
    } else removeBar(p, seasonBars);
    if (c.sidebar) {
      Board board = boards.get(p.getUniqueId());
      if (board == null && p.getScoreboard() == Bukkit.getScoreboardManager().getMainScoreboard()) {
        var assigned = Bukkit.getScoreboardManager().getNewScoreboard();
        var obj =
            assigned.registerNewObjective(
                "ws_stage", Criteria.DUMMY, PlayModule.format(c.sidebarTitle, v));
        obj.setDisplaySlot(DisplaySlot.SIDEBAR);
        board = new Board(p.getScoreboard(), assigned, obj);
        boards.put(p.getUniqueId(), board);
        p.setScoreboard(assigned);
      }
      if (board != null && p.getScoreboard() == board.assigned) {
        board.objective.displayName(PlayModule.format(c.sidebarTitle, v));
        for (int i = 0; i < c.sidebarLines.size(); i++) {
          Score row = board.objective.getScore("ws_" + i);
          row.customName(PlayModule.format(c.sidebarLines.get(i), v));
          row.setScore(c.sidebarLines.size() - i);
        }
      }
    }
    if (p.getOpenInventory().getTopInventory().getHolder() instanceof Menu m) {
      if (play.active(p)) render(p, m);
      else p.closeInventory();
    }
  }

  void open(Player p, boolean altar, int page) {
    if (!play.active(p) || !p.hasPermission("worldstage.use")) return;
    open(p, altar ? "altar" : "codex", page);
  }

  private void open(Player p, String section, int page) {
    if (!play.active(p) || !p.hasPermission("worldstage.use")) return;
    if (!play.honors.discovery.containsKey(p.getUniqueId())) play.honors.loadDiscovery(p);
    var c = play.cfg;
    String title =
        switch (section) {
          case "altar" -> c.altarTitle;
          case "codex" -> c.codexTitle;
          default -> c.archiveTitles.get(section);
        };
    Menu m = new Menu(section, Math.max(0, page), c.size, PlayModule.format(title, play.vars(p)));
    render(p, m);
    p.openInventory(m.inventory);
  }

  boolean click(InventoryClickEvent e, Player p) {
    if (!(e.getView().getTopInventory().getHolder() instanceof Menu m)) return false;
    e.setCancelled(true);
    if (e.getRawSlot() < 0 || e.getClickedInventory() != m.inventory || e.getCurrentItem() == null)
      return true;
    var c = play.cfg;
    int slot = e.getRawSlot();
    if (!play.active(p) || !p.hasPermission("worldstage.use")) return true;
    // Run menu changes after the click transaction completes.
    Bukkit.getScheduler()
        .runTask(
            play.host,
            () -> {
              if (!p.isOnline()
                  || !play.active(p)
                  || !p.hasPermission("worldstage.use")
                  || p.getOpenInventory().getTopInventory() != m.inventory
                  || play.cfg != c) return;
              if (slot == c.buttons.get("switch").slot()) {
                if (m.section.equals("codex") && !c.remote) {
                  play.notice("no-remote", p, Map.of());
                  return;
                }
                open(p, m.section.equals("codex") ? "altar" : "codex", 0);
              } else if (slot == c.buttons.get("previous").slot() && m.page > 0)
                open(p, m.section, m.page - 1);
              else if (slot == c.buttons.get("next").slot()) open(p, m.section, m.page + 1);
              else if (slot == c.buttons.get("hall").slot()) open(p, "hall", 0);
              else if (slot == c.buttons.get("history").slot()) open(p, "history", 0);
              else if (slot == c.buttons.get("discoveries").slot()) open(p, "discoveries", 0);
              else if (m.altar && slot == c.buttons.get("item").slot())
                play.host.donate(p, "item", c.buttons.get("item").amount());
              else if (m.altar && slot == c.buttons.get("coin").slot())
                play.host.donate(p, "coin", c.buttons.get("coin").amount());
            });
    return true;
  }

  private void render(Player p, Menu m) {
    var c = play.cfg;
    var v = play.vars(p);
    var h = play.host;
    Inventory inv = m.inventory;
    v.put("donated", PlayModule.num(h.donated(p.getUniqueId())));
    int rank = h.rank(p.getUniqueId());
    v.put("rank", rank > 0 ? "" + rank : "—");
    fixed(
        inv,
        "summary",
        v,
        c.rewardPreview.stream().map(line -> PlayModule.format(line, v)).toList());
    fixed(inv, "switch", v, List.of());
    List<String[]> archive = new ArrayList<>();
    if (m.section.equals("hall"))
      c.milestonesById.forEach(
          (id, ms) ->
              archive.add(new String[] {ms.name(), play.honors.winners.getOrDefault(id, "尚未达成")}));
    if (m.section.equals("history"))
      for (String line : h.history().lines().toList())
        if (!line.isBlank()) archive.add(new String[] {line, "文明推进纪事"});
    if (m.section.equals("discoveries")) {
      var found = play.honors.discovery.getOrDefault(p.getUniqueId(), Set.of());
      h.worldModule().siteIds().stream()
          .sorted()
          .forEach(id -> archive.add(new String[] {id, found.contains(id) ? "已发现" : "尚未探索"}));
    }
    boolean browsingArchive = c.archiveTitles.containsKey(m.section);
    int perPage = c.slots.size(),
        total =
            browsingArchive
                ? archive.size()
                : m.altar ? h.current().conditions().size() : h.stages().size();
    for (int n = 0; n < perPage; n++) {
      int idx = m.page * perPage + n, slot = c.slots.get(n);
      if (idx >= total) {
        set(inv, slot, null);
        continue;
      }
      var data = new HashMap<>(v);
      if (browsingArchive) {
        var r = archive.get(idx);
        data.put("title", r[0]);
        data.put("detail", r[1]);
        set(inv, slot, item(c.buttons.get("record"), null, data, List.of()));
        continue;
      }
      if (m.altar) {
        var cond = h.current().conditions().get(idx);
        data.put("label", c.labels.getOrDefault(cond.id(), cond.id()));
        int filled =
            (int)
                Math.max(
                    0,
                    Math.min(
                        c.segments,
                        Math.floor(
                            c.segments * h.progress(cond.id()) / Math.max(1.0, cond.goal()))));
        data.put(
            "bar",
            "<green>" + "▰".repeat(filled) + "<dark_gray>" + "▱".repeat(c.segments - filled));
        data.put("id", cond.id());
        data.put("type", c.conditionTypes.getOrDefault(cond.type(), cond.type()));
        data.put("target", cond.target());
        data.put("goal", PlayModule.num(cond.goal()));
        data.put("value", PlayModule.num(h.progress(cond.id())));
        set(inv, slot, item(c.buttons.get("condition"), null, data, List.of()));
      } else {
        Stage stage = h.stages().get(idx);
        data.put("stage", stage.name());
        data.put("description", stage.description());
        data.put("cap", "" + stage.cap());
        data.put("radius", PlayModule.num(stage.radius()));
        data.put("tags", String.join("、", stage.tags()));
        data.put(
            "state",
            stage.number() == h.stage() ? "当前时代" : stage.number() < h.stage() ? "已解锁" : "待解锁");
        set(inv, slot, item(c.buttons.get("stage"), stage.icon(), data, List.of()));
      }
    }
    if (m.altar) {
      for (String key : List.of("coin", "item")) {
        v.put("amount", "" + c.buttons.get(key).amount());
        fixed(inv, key, v, List.of());
      }
      var board = new ArrayList<Component>();
      h.leaders().entrySet().stream()
          .limit(10)
          .forEach(
              entry ->
                  board.add(
                      Component.text(
                          (board.size() + 1)
                              + ". "
                              + entry.getKey()
                              + " · "
                              + PlayModule.num(entry.getValue()))));
      fixed(inv, "leaders", v, board);
    }
    var hall = new ArrayList<Component>();
    play.honors.winners.forEach(
        (id, name) -> {
          var entry = c.milestonesById.get(id);
          hall.add(Component.text((entry == null ? id : entry.name()) + " · " + name));
        });
    fixed(inv, "hall", v, hall);
    var found = play.honors.discovery.getOrDefault(p.getUniqueId(), Set.of());
    List<Component> log =
        play.host.worldModule().siteIds().stream()
            .sorted()
            .map(id -> (Component) Component.text((found.contains(id) ? "✓ " : "· ") + id))
            .toList();
    fixed(inv, "discoveries", v, log);
    List<Component> timeline =
        Arrays.stream(h.history().split("\\R"))
            .filter(line -> !line.isBlank())
            .map(Component::text)
            .map(x -> (Component) x)
            .toList();
    fixed(inv, "history", v, timeline);
    if (m.page > 0) fixed(inv, "previous", v, List.of());
    else set(inv, c.buttons.get("previous").slot(), null);
    if ((m.page + 1) * perPage < total) fixed(inv, "next", v, List.of());
    else set(inv, c.buttons.get("next").slot(), null);
  }

  private void fixed(Inventory inv, String id, Map<String, String> v, List<Component> extra) {
    var b = play.cfg.buttons.get(id);
    set(inv, b.slot(), item(b, null, v, extra));
  }

  private void set(Inventory inv, int slot, ItemStack item) {
    if (!Objects.equals(inv.getItem(slot), item)) inv.setItem(slot, item);
  }

  private ItemStack item(
      PlayConfig.Button b, Material override, Map<String, String> v, List<Component> extra) {
    ItemStack stack = new ItemStack(override == null ? b.material() : override);
    stack.editMeta(
        meta -> {
          meta.displayName(PlayModule.format(b.name(), v));
          List<Component> lore = new ArrayList<>();
          for (String line : b.lore()) lore.add(PlayModule.format(line, v));
          lore.addAll(extra);
          meta.lore(lore);
          if (meta instanceof SkullMeta skull && !b.texture().isBlank()) {
            var profile =
                Bukkit.createPlayerProfile(
                    UUID.nameUUIDFromBytes(b.texture().getBytes(StandardCharsets.UTF_8)));
            try {
              var t = profile.getTextures();
              t.setSkin(
                  URI.create("https://textures.minecraft.net/texture/" + b.texture()).toURL());
              profile.setTextures(t);
              skull.setOwnerProfile(profile);
            } catch (MalformedURLException ex) {
              throw new IllegalArgumentException("ui.yml texture", ex);
            }
          }
        });
    return stack;
  }
}
