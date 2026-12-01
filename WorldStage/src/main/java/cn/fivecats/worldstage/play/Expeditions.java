package cn.fivecats.worldstage.play;

import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.event.world.ChunkLoadEvent;

/** Scheduled and exploration-driven structures all enter the same protected site generator. */
final class Expeditions {
  record Config(
      boolean meteor,
      String meteorSite,
      String world,
      Cron at,
      int firstDays,
      int attempts,
      double inner,
      double outer,
      int fuzz,
      String announcement,
      boolean wonder,
      String wonderSite,
      String condition,
      int offsetX,
      int offsetZ,
      int retrySeconds,
      boolean supply,
      String supplySite,
      double chance) {
    Config(ConfigurationSection e) {
      this(
          PlayConfig.bool(e, "meteor.enabled"),
          id(e, "meteor.structure"),
          PlayConfig.required(e, "meteor.world"),
          new Cron(PlayConfig.required(e, "meteor.cron")),
          PlayConfig.positive(e.getInt("meteor.first-days"), "meteor.first-days"),
          e.getInt("meteor.attempts"),
          PlayConfig.range(e.getDouble("meteor.min-fraction"), 0, 1, "meteor.min-fraction"),
          PlayConfig.range(e.getDouble("meteor.max-fraction"), 0, 1, "meteor.max-fraction"),
          PlayConfig.nonnegative(e, "meteor.fuzz"),
          PlayConfig.required(e, "meteor.announce"),
          PlayConfig.bool(e, "wonder.enabled"),
          id(e, "wonder.structure"),
          PlayConfig.required(e, "wonder.condition"),
          e.getInt("wonder.offset-x"),
          e.getInt("wonder.offset-z"),
          PlayConfig.positive(e.getInt("wonder.retry-seconds"), "wonder.retry-seconds"),
          PlayConfig.bool(e, "supply.enabled"),
          id(e, "supply.structure"),
          PlayConfig.range(e.getDouble("supply.chance"), 0, 1, "supply.chance"));
      if (outer <= inner || fuzz > 100000 || attempts < 1 || attempts > 32)
        throw new IllegalArgumentException("events.yml meteor 环带、尝试次数或模糊坐标范围有误");
    }

    static String id(ConfigurationSection s, String key) {
      String v = PlayConfig.required(s, key);
      if (!v.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException(key + " 遗迹 ID 无效");
      return v;
    }
  }

  record Job(long season, long entry, String site, Location target) {}

  private final PlayModule play;
  private long doneEntry = -1, nextAttempt;
  private Job pending;

  Expeditions(PlayModule play) {
    this.play = play;
  }

  void start() {
    play.host.async(
        c -> {
          try (var s = c.createStatement()) {
            s.executeUpdate(
                "CREATE TABLE IF NOT EXISTS ws_play_wonders (season BIGINT NOT NULL, entry_id"
                    + " BIGINT NOT NULL, status VARCHAR(12) NOT NULL, expires BIGINT NOT NULL,"
                    + " PRIMARY KEY(season,entry_id))");
          }
          return null;
        },
        ok -> {});
  }

  void reset() {
    doneEntry = -1;
    nextAttempt = 0;
    pending = null;
  }

  void tick(long now, boolean firstTickInMinute) {
    var c = play.cfg.expeditions;
    if (c.wonder
        && doneEntry != play.host.entryToken()
        && now >= nextAttempt
        && !play.cfg.sites.isEmpty()) {
      var cond =
          play.host.current().conditions().stream()
              .filter(x -> x.id().equals(c.condition))
              .findFirst()
              .orElse(null);
      if (cond != null && play.host.progress(c.condition) >= cond.goal()) attemptWonder(c, now);
    }
    if (!firstTickInMinute
        || !c.meteor
        || now - play.host.state().started() >= c.firstDays * 86400000L) return;
    if (!c.at.matches(Instant.ofEpochMilli(now).atZone(play.cfg.timezone))) return;
    World w = Bukkit.getWorld(c.world);
    if (w == null || !play.host.controls(w)) return;
    long entry = play.host.entryToken();
    play.host.once(
        "meteor-" + now / 60000,
        PlayModule.GLOBAL,
        ok -> {
          if (ok) meteor(c, w, entry, c.attempts);
        });
  }

  private void attemptWonder(Config c, long now) {
    nextAttempt = now + c.retrySeconds * 1000L;
    Job candidate = null;
    for (var altar :
        play.cfg.sites.stream()
            .sorted(
                Comparator.comparing(PlayConfig.Site::world)
                    .thenComparingInt(PlayConfig.Site::x)
                    .thenComparingInt(PlayConfig.Site::z))
            .toList()) {
      World w = Bukkit.getWorld(altar.world());
      if (w == null || !play.host.controls(w)) continue;
      int x = altar.x() + c.offsetX * play.host.stage(),
          z = altar.z() + c.offsetZ * play.host.stage();
      if (w.isChunkLoaded(x >> 4, z >> 4)) {
        candidate =
            new Job(
                play.host.state().season(),
                play.host.entryToken(),
                c.wonderSite,
                new Location(w, x, w.getHighestBlockYAt(x, z) + 1, z));
        break;
      }
    }
    if (candidate == null) return;
    Job job = candidate;
    play.host.async(
        conn -> {
          try (var check =
              conn.prepareStatement(
                  "SELECT status,expires FROM ws_play_wonders WHERE season=? AND entry_id=?")) {
            check.setLong(1, job.season);
            check.setLong(2, job.entry);
            try (var rows = check.executeQuery()) {
              if (rows.next()) {
                if ("COMPLETE".equals(rows.getString(1))) return 2;
                if (rows.getLong(2) > now) return 0;
              }
            }
          }
          try (var remove =
              conn.prepareStatement("DELETE FROM ws_play_wonders WHERE season=? AND entry_id=?")) {
            remove.setLong(1, job.season);
            remove.setLong(2, job.entry);
            remove.executeUpdate();
          }
          try (var insert =
              conn.prepareStatement(
                  "INSERT INTO ws_play_wonders (season,entry_id,status,expires) VALUES"
                      + " (?,?,?,?)")) {
            insert.setLong(1, job.season);
            insert.setLong(2, job.entry);
            insert.setString(3, "RESERVED");
            insert.setLong(4, now + Math.max(30000L, c.retrySeconds * 1000L));
            insert.executeUpdate();
          }
          return 1;
        },
        status -> {
          if (job.season != play.host.state().season() || job.entry != play.host.entryToken())
            return;
          if (status == 2) {
            doneEntry = job.entry;
            pending = null;
            return;
          }
          if (status == 1) {
            pending = job;
            if (!play.host.worldModule().spawn(job.site, job.target)) pending = null;
          }
        });
  }

  void placed(String id, Location location) {
    Job j = pending;
    if (j == null
        || !id.equals(j.site)
        || !location.getWorld().equals(j.target.getWorld())
        || location.getBlockX() != j.target.getBlockX()
        || location.getBlockZ() != j.target.getBlockZ()) return;
    pending = null;
    doneEntry = j.entry;
    play.host.async(
        c -> {
          try (var q =
              c.prepareStatement(
                  "UPDATE ws_play_wonders SET status='COMPLETE',expires=0 WHERE season=? AND"
                      + " entry_id=?")) {
            q.setLong(1, j.season);
            q.setLong(2, j.entry);
            q.executeUpdate();
          }
          return true;
        },
        ok -> {});
  }

  private void meteor(Config c, World w, long entry, int attempts) {
    if (attempts <= 0 || play.host.entryToken() != entry || play.cfg.expeditions != c) return;
    double radius = w.getWorldBorder().getSize() / 2.0;
    var center = w.getWorldBorder().getCenter();
    var rand = ThreadLocalRandom.current();
    double edge = radius * rand.nextDouble(c.inner, c.outer),
        side = rand.nextDouble(-edge, edge),
        direction = rand.nextBoolean() ? edge : -edge;
    boolean vertical = rand.nextBoolean();
    int chunkX = ((int) Math.floor(center.getX() + (vertical ? direction : side))) >> 4,
        chunkZ = ((int) Math.floor(center.getZ() + (vertical ? side : direction))) >> 4;
    int x = (chunkX << 4) + 4, z = (chunkZ << 4) + 4;
    w.getChunkAtAsync(chunkX, chunkZ, true)
        .thenAccept(
            chunk -> {
              if (!play.host.isEnabled()) return;
              Bukkit.getScheduler()
                  .runTask(
                      play.host,
                      () -> {
                        if (entry != play.host.entryToken() || play.cfg.expeditions != c) return;
                        boolean accepted =
                            w.isChunkLoaded(chunkX, chunkZ)
                                && play.host
                                    .worldModule()
                                    .spawn(
                                        c.meteorSite,
                                        new Location(w, x, w.getHighestBlockYAt(x, z) + 1, z));
                        if (!accepted) meteor(c, w, entry, attempts - 1);
                      });
            });
  }

  void chunk(ChunkLoadEvent e) {
    var c = play.cfg.expeditions;
    World w = e.getWorld();
    if (!c.supply
        || !e.isNewChunk()
        || !play.host.controls(w)
        || play.host.stage() <= 1
        || Math.random() >= c.chance) return;
    int stage = play.host.stage();
    var center = w.getWorldBorder().getCenter();
    int x = (e.getChunk().getX() << 4) + 4, z = (e.getChunk().getZ() << 4) + 4;
    double distance = Math.max(Math.abs(x - center.getX()), Math.abs(z - center.getZ()));
    if (distance <= play.host.worldModule().stageRadius(w, stage - 1)
        || distance > play.host.worldModule().stageRadius(w, stage)) return;
    long entry = play.host.entryToken();
    Bukkit.getScheduler()
        .runTask(
            play.host,
            () -> {
              if (entry == play.host.entryToken() && w.isChunkLoaded(x >> 4, z >> 4))
                play.host
                    .worldModule()
                    .spawn(c.supplySite, new Location(w, x, w.getHighestBlockYAt(x, z) + 1, z));
            });
  }
}
