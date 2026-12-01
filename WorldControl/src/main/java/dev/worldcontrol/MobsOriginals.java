package dev.worldcontrol;

import org.bukkit.block.CreatureSpawner;
import org.bukkit.block.TileState;
import org.bukkit.block.TrialSpawner;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.spawner.TrialSpawnerConfiguration;
import static dev.worldcontrol.MobsProfile.tag;

/** Keep the native tuning fields while the runtime rules are active. Only tuning
 * fields are copied back: trial progress, counters, players and surrounding blocks survive. */
final class MobsOriginals {
    static boolean has(TileState tile) {return tile.getPersistentDataContainer().has(tag("native"),PersistentDataType.BYTE_ARRAY);}
    static void remember(TileState tile) {
        if(has(tile))return;
        ItemStack item=new ItemStack(tile.getType());
        if(!(item.getItemMeta() instanceof BlockStateMeta meta))throw new IllegalStateException("刷怪笼物品缺少 BlockStateMeta");
        meta.setBlockState(tile);item.setItemMeta(meta);
        tile.getPersistentDataContainer().set(tag("native"),PersistentDataType.BYTE_ARRAY,item.serializeAsBytes());
        tile.getChunk().getPersistentDataContainer().set(tag("managed_spawners"),PersistentDataType.BYTE,(byte)1);
    }
    static void restore(TileState tile) {
        byte[] original=tile.getPersistentDataContainer().get(tag("native"),PersistentDataType.BYTE_ARRAY);
        if(original==null)return;
        ItemStack item=ItemStack.deserializeBytes(original);
        if(!(item.getItemMeta() instanceof BlockStateMeta meta))return;
        var saved=meta.getBlockState();
        if(saved instanceof CreatureSpawner old && tile instanceof CreatureSpawner now) {
            setDelayRange(now,old.getMinSpawnDelay(),old.getMaxSpawnDelay());
            now.setSpawnCount(old.getSpawnCount());now.setSpawnRange(old.getSpawnRange());
        } else if(saved instanceof TrialSpawner old && tile instanceof TrialSpawner now) {
            copy(old.getNormalConfiguration(),now.getNormalConfiguration());
            copy(old.getOminousConfiguration(),now.getOminousConfiguration());
        } else return;
        tile.getPersistentDataContainer().remove(tag("native"));
        tile.getPersistentDataContainer().remove(tag("trial_original_o"));
        tile.getPersistentDataContainer().remove(tag("trial_original_n"));
        tile.update(false,false);
    }
    static void setDelayRange(CreatureSpawner s,int min,int max) {
        if(max>s.getMaxSpawnDelay())s.setMaxSpawnDelay(max);
        if(min!=s.getMinSpawnDelay())s.setMinSpawnDelay(min);
        if(max!=s.getMaxSpawnDelay())s.setMaxSpawnDelay(max);
    }
    private static void copy(TrialSpawnerConfiguration old, TrialSpawnerConfiguration now) {
        now.setBaseSpawnsBeforeCooldown(old.getBaseSpawnsBeforeCooldown());
        now.setAdditionalSpawnsBeforeCooldown(old.getAdditionalSpawnsBeforeCooldown());
        now.setBaseSimultaneousEntities(old.getBaseSimultaneousEntities());
        now.setAdditionalSimultaneousEntities(old.getAdditionalSimultaneousEntities());
        now.setDelay(old.getDelay());now.setSpawnRange(old.getSpawnRange());
        now.setPotentialSpawns(old.getPotentialSpawns()); now.setPossibleRewards(old.getPossibleRewards());
    }
}

