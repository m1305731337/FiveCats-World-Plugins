package dev.worldcontrol;

import java.util.*;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.world.LootGenerateEvent;
import org.bukkit.inventory.*;
import org.bukkit.loot.*;
import org.bukkit.persistence.*;

final class StructuresLoot implements Listener {
    record Item(Material material,int min,int max,int weight, Map<Enchantment,Integer> enchants) {}
    record Drops(NamespacedKey table,boolean personal,int rolls,List<Item> items,int weight) {}
    private final WorldControl plugin;
    private final NamespacedKey structure,rule,unfilled;
    StructuresLoot(WorldControl plugin) {
        this.plugin=plugin;
        structure=new NamespacedKey(plugin,"loot_structure");rule=new NamespacedKey(plugin,"loot_rule");
        unfilled=new NamespacedKey(plugin,"loot_unfilled");
    }
    static Drops compile(ConfigurationSection d) {
        NamespacedKey table=d.contains("table")?Structures.key(Structures.required(d,"table")):null;
        int rolls=Structures.number(d,"rolls",1,1,54);
        List<Item> items=new ArrayList<>(); int total=0;
        for (Map<?,?> row:d.getMapList("items")) {
            Material m=Material.matchMaterial(String.valueOf(row.get("item")));
            if (m==null || !m.isItem() || m.isAir()) throw Structures.bad(d,"未知战利品物品 "+row.get("item"));
            int min=integer(row,"min",1,1,m.getMaxStackSize()),max=integer(row,"max",min,min,m.getMaxStackSize());
            int weight=integer(row,"weight",1,1,1000000);
            Map<Enchantment,Integer> enchants=new LinkedHashMap<>();
            if (row.get("enchantments") instanceof Map<?,?> values) for (var entry:values.entrySet()) {
                Enchantment ench=Registry.ENCHANTMENT.get(Structures.key(String.valueOf(entry.getKey())));
                if (ench==null || !(entry.getValue() instanceof Number level) || level.intValue()<1 || level.intValue()>255)
                    throw Structures.bad(d,"无效附魔 "+entry.getKey());
                enchants.put(ench,level.intValue());
            }
            total=Math.addExact(total,weight); items.add(new Item(m,min,max,weight,Map.copyOf(enchants)));
        }
        if ((table==null)==items.isEmpty()) throw Structures.bad(d,"设置 table 或 items 其中一个");
        return new Drops(table,d.getBoolean("per-player"),rolls,List.copyOf(items),total);
    }
    private static int integer(Map<?,?> row,String key,int fallback,int min,int max) {
        if (!row.containsKey(key)) return fallback;
        Object n=row.get(key);
        if (!(n instanceof Integer i) || i<min || i>max) throw new IllegalArgumentException("战利品 "+key+" 超出 "+min+".."+max);
        return i;
    }
    void mark(Container c,String target,Structures.Entry spec) {
        c.getPersistentDataContainer().set(structure,PersistentDataType.STRING,target);
        c.getPersistentDataContainer().set(rule,PersistentDataType.STRING,spec.id());
        Lootable lootable=(Lootable)c;
        // Some structure templates apply their real table later. A marker also supports truly tableless containers.
        if(lootable.getLootTable()==null) c.getPersistentDataContainer().set(unfilled,PersistentDataType.BYTE,(byte)1);
    }
    private Drops rule(Container c) {
        PersistentDataContainer pdc=c.getPersistentDataContainer();
        String type=pdc.get(structure,PersistentDataType.STRING), id=pdc.get(rule,PersistentDataType.STRING);
        if (id==null || type==null) return null;
        for (Structures.Entry e:plugin.view(c.getWorld().getName()).structures().chain(type,"loot")) {
            if (e.id().equals(id)) return (Drops)e.value();
        }
        return null;
    }
    private static List<Container> containers(InventoryHolder holder) {
        if (holder instanceof Container c) return List.of(c);
        if (holder instanceof DoubleChest d) {
            ArrayList<Container> sides=new ArrayList<>(2);
            if (d.getLeftSide() instanceof Container c) sides.add(c);
            if (d.getRightSide() instanceof Container c) sides.add(c);
            return sides;
        }
        return List.of();
    }
    private static List<ItemStack> roll(Drops d,Random rng,LootContext context) {
        if (d.table()!=null) {
            LootTable table=Bukkit.getLootTable(d.table());
            if (table==null) throw new IllegalArgumentException("战利品表不存在 "+d.table());
            return List.copyOf(table.populateLoot(rng,context));
        }
        ArrayList<ItemStack> result=new ArrayList<>(d.rolls());
        for (int r=0;r<d.rolls();r++) {
            int choice=rng.nextInt(d.weight());
            for (Item i:d.items()) {
                choice-=i.weight();
                if (choice>=0) continue;
                ItemStack item=new ItemStack(i.material(),rng.nextInt(i.min(),i.max()+1));
                item.addUnsafeEnchantments(i.enchants()); result.add(item); break;
            }
        }
        return result;
    }
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true)
    public void shared(LootGenerateEvent event) {
        for (Container c:containers(event.getInventoryHolder())) {
            Drops d=rule(c); if (d==null) continue;
            if (d.personal()) event.setLoot(List.of());
            else {
                Random rng=new Random(c.getWorld().getSeed() ^ c.getLocation().toBlockKey());
                event.setLoot(roll(d,rng,event.getLootContext()));
            }
            removeMarker(c);
            return;
        }
    }
    private void removeMarker(Container c) {
        if(c.getBlock().getState(false) instanceof Container live && live.getPersistentDataContainer().has(unfilled)) {
            live.getPersistentDataContainer().remove(unfilled);
            live.update(false,false);
        }
    }
    private void fillTableless(Container c,Drops d,Player p) {
        if(!(c.getBlock().getState(false) instanceof Container live) || !(live instanceof Lootable l)
            || l.getLootTable()!=null || !live.getPersistentDataContainer().has(unfilled)) return;
        Inventory inv=live instanceof Chest ch?ch.getBlockInventory():live.getInventory();
        Random rng=new Random(live.getWorld().getSeed() ^ live.getLocation().toBlockKey());
        List<ItemStack> result=roll(d,rng,new LootContext.Builder(live.getLocation()).killer(p).build());
        // Mirror a finite chest: existing contents stay in their slots and excess rolls are discarded.
        inv.addItem(result.toArray(ItemStack[]::new));
        removeMarker(live);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void claim(InventoryOpenEvent e) {
        if (!(e.getPlayer() instanceof Player p)) return;
        for (Container c:containers(e.getInventory().getHolder())) {
            Drops d=rule(c);
            if (d==null) continue;
            if (!d.personal()) {if(p.getGameMode()!=GameMode.SPECTATOR) fillTableless(c,d,p);continue;}
            e.setCancelled(true);
            if (p.getGameMode()==GameMode.SPECTATOR) return;
            NamespacedKey claim=new NamespacedKey(plugin,"reward/"+c.getWorld().getUID()+"/"+c.getX()+"/"+c.getY()+"/"+c.getZ());
            PersistentDataContainer pdc=p.getPersistentDataContainer();
            if (pdc.has(claim)) {p.sendMessage("§7你已经领取过这个宝箱。"); continue;}
            long seed=c.getWorld().getSeed() ^ c.getLocation().toBlockKey() ^ p.getUniqueId().getLeastSignificantBits();
            var rewards=roll(d,new Random(seed),new LootContext.Builder(c.getLocation()).killer(p).build());
            // Simulate the complete inventory change, so lack of space never consumes the claim.
            Inventory copy=Bukkit.createInventory(null,36);
            ItemStack[] old=p.getInventory().getStorageContents();
            for (int i=0;i<old.length;i++) if (old[i]!=null) copy.setItem(i,old[i].clone());
            if (!copy.addItem(rewards.toArray(ItemStack[]::new)).isEmpty()) {
                p.sendMessage("§e背包空间不足，整理后可以再次领取。"); return;
            }
            p.getInventory().setStorageContents(copy.getContents());
            pdc.set(claim,PersistentDataType.BYTE,(byte)1);
            p.sendMessage("§a已领取个人遗迹宝箱，物品已放入背包。");
        }
    }
}
