package cn.fivecats.worldstage.play;

import java.sql.*;
import java.util.*;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

final class Honors {
  private final PlayModule play;
  Map<String, String> winners = Map.of();
  final Map<UUID, Set<String>> discovery = new HashMap<>();

  void loadDiscovery(Player player) {
    UUID uuid = player.getUniqueId();
    long season = play.host.state().season();
    play.host
        .database()
        .submit(
            c -> {
              Set<String> seen = new HashSet<>();
              try (var ps =
                  c.prepareStatement(
                      "SELECT event_key FROM ws_claims WHERE player_id=? AND season=? AND event_key"
                          + " LIKE ?")) {
                ps.setString(1, uuid.toString());
                ps.setLong(2, season);
                ps.setString(3, "site-seen:%");
                try (var rs = ps.executeQuery()) {
                  while (rs.next()) seen.add(rs.getString(1).substring("site-seen:".length()));
                }
              }
              return seen;
            })
        .whenComplete(
            (seen, err) ->
                onMain(
                    () -> {
                      if (err == null && player.isOnline() && season == play.host.state().season())
                        discovery.put(uuid, seen);
                    }));
  }

  Honors(PlayModule play) {
    this.play = play;
  }

  void start() {
    play.host
        .database()
        .submit(
            c -> {
              try (var st = c.createStatement()) {
                st.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS ws_play_honors (season BIGINT NOT NULL, milestone"
                        + " VARCHAR(128) NOT NULL, player_id CHAR(36) NOT NULL, player_name"
                        + " VARCHAR(64) NOT NULL, attained BIGINT NOT NULL, PRIMARY"
                        + " KEY(season,milestone))");
              }
              return null;
            })
        .exceptionally(
            e -> {
              play.host.getLogger().severe("名人堂表初始化失败 " + e.getMessage());
              return null;
            });
  }

  void load(long season) {
    play.host
        .database()
        .submit(
            c -> {
              var map = new LinkedHashMap<String, String>();
              try (var ps =
                  c.prepareStatement(
                      "SELECT milestone,player_name FROM ws_play_honors WHERE season=? ORDER BY"
                          + " attained,milestone")) {
                ps.setLong(1, season);
                try (var rs = ps.executeQuery()) {
                  while (rs.next()) map.put(rs.getString(1), rs.getString(2));
                }
              }
              return Collections.unmodifiableMap(map);
            })
        .whenComplete(
            (map, err) ->
                onMain(
                    () -> {
                      if (err != null) {
                        play.host.getLogger().warning("名人堂读取失败 " + err.getMessage());
                        return;
                      }
                      if (play.host.state().season() == season) winners = map;
                    }));
  }

  void claim(Player p, String id, Consumer<Boolean> reply) {
    long season = play.host.state().season();
    String uuid = p.getUniqueId().toString(), name = p.getName();
    play.host
        .database()
        .submit(
            c -> {
              try (var ps = c.prepareStatement("SELECT season FROM ws_core WHERE id=1");
                  var rs = ps.executeQuery()) {
                if (!rs.next() || rs.getLong(1) != season) return false;
              }
              try (var ps =
                  c.prepareStatement(
                      "SELECT player_id FROM ws_play_honors WHERE season=? AND milestone=?")) {
                ps.setLong(1, season);
                ps.setString(2, id);
                try (var rs = ps.executeQuery()) {
                  if (rs.next()) return false;
                }
              }
              try (var ps =
                  c.prepareStatement(
                      "INSERT INTO ws_play_honors (season,milestone,player_id,player_name,attained)"
                          + " VALUES (?,?,?,?,?)")) {
                ps.setLong(1, season);
                ps.setString(2, id);
                ps.setString(3, uuid);
                ps.setString(4, name);
                ps.setLong(5, System.currentTimeMillis());
                ps.executeUpdate();
                return true;
              }
            })
        .whenComplete(
            (won, err) ->
                onMain(
                    () -> {
                      if (err != null) {
                        play.host.getLogger().warning("首达结算失败 " + err.getMessage());
                        reply.accept(false);
                        return;
                      }
                      if (play.host.state().season() == season) {
                        if (won) {
                          var map = new LinkedHashMap<>(winners);
                          map.put(id, name);
                          winners = Collections.unmodifiableMap(map);
                        } else load(season);
                      }
                      reply.accept(won);
                    }));
  }

  private void onMain(Runnable work) {
    if (play.host.isEnabled()) Bukkit.getScheduler().runTask(play.host, work);
  }
}
