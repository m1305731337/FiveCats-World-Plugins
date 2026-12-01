package cn.fivecats.worldstage.play;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.*;
import org.bukkit.inventory.ItemStack;

final class RegionEvents {
  record Drop(Material item, double chance, int min, int max) {}

  record Config(
      double health,
      double damage,
      double spirit,
      double spawnRate,
      double eliteRate,
      double moonSpirit,
      List<String> start,
      List<String> end,
      List<Drop> drops) {
    Config(ConfigurationSection e) {
      this(
          factor(e, "corruption.monster-health"),
          factor(e, "corruption.monster-damage"),
          factor(e, "corruption.spirit-drain"),
          factor(e, "blood-moon.spawn-multiplier"),
          factor(e, "blood-moon.elite-multiplier"),
          factor(e, "blood-moon.spirit-drain"),
          e.getStringList("blood-moon.start-commands"),
          e.getStringList("blood-moon.end-commands"),
          drops(e));
    }

    private static double factor(ConfigurationSection s, String k) {
      if (!s.isDouble(k) && !s.isInt(k)) throw new IllegalArgumentException(k + " 需要数值");
      return PlayConfig.range(s.getDouble(k), 0.01, 100, k);
    }

    private static List<Drop> drops(ConfigurationSection e) {
      List<Drop> out = new ArrayList<>();
      ConfigurationSection s = PlayConfig.section(e, "corruption.drops");
      for (String id : s.getKeys(false)) {
        ConfigurationSection row = PlayConfig.section(s, id);
        int low = PlayConfig.positive(row.getInt("min"), id + ".min"),
            high = PlayConfig.positive(row.getInt("max"), id + ".max");
        Material mat = PlayConfig.material(id);
        if (!mat.isItem() || mat.isAir() || high < low || high > mat.getMaxStackSize())
          throw new IllegalArgumentException("corruption.drops." + id + " 数量范围无效");
        out.add(new Drop(mat, PlayConfig.range(row.getDouble("chance"), 0, 1, id), low, high));
      }
      return List.copyOf(out);
    }
  }

  private RegionEvents() {}

  static boolean corrupted(PlayModule play, Location location) {
    if (!play.cfg.corruption || !play.host.controls(location.getWorld())) return false;
    WorldBorder border = location.getWorld().getWorldBorder();
    Location center = border.getCenter();
    return Math.max(
            Math.abs(location.getX() - center.getX()), Math.abs(location.getZ() - center.getZ()))
        >= play.cfg.corruptFraction * border.getSize() / 2;
  }

  static void strengthen(PlayModule play, LivingEntity mob) {
    if (!(mob instanceof Monster) || !corrupted(play, mob.getLocation())) return;
    var hp = mob.getAttribute(Attribute.MAX_HEALTH);
    if (hp != null) {
      hp.setBaseValue(Math.min(1024, hp.getBaseValue() * play.cfg.regions.health));
      mob.setHealth(hp.getValue());
    }
  }

  static void addDrops(PlayModule play, LivingEntity mob, List<ItemStack> drops) {
    if (!(mob instanceof Monster) || !corrupted(play, mob.getLocation())) return;
    var r = ThreadLocalRandom.current();
    for (Drop drop : play.cfg.regions.drops)
      if (r.nextDouble() < drop.chance)
        drops.add(new ItemStack(drop.item, r.nextInt(drop.min, drop.max + 1)));
  }
}
