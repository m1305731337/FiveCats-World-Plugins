package dev.worldcontrol;

import org.bukkit.*;
import org.bukkit.attribute.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.inventory.*;
import org.bukkit.loot.LootTable;
import org.bukkit.persistence.*;
import org.bukkit.potion.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import static dev.worldcontrol.MobsRules.*;

final class MobsProfile {
    record Modifier(Attribute attribute, AttributeModifier.Operation operation,double min,double max) {}
    record Item(Material material,int amount,Map<Enchantment,Integer> enchants,float drop) {
        ItemStack stack() {
            ItemStack item=new ItemStack(material,amount);
            enchants.forEach(item::addUnsafeEnchantment);
            return item;
        }
    }
    private final List<Modifier> attributes=new ArrayList<>();
    private final List<PotionEffect> effects=new ArrayList<>();
    private final Map<EquipmentSlot,Item> gear=new EnumMap<>(EquipmentSlot.class);
    private final String name;
    private final Boolean visible,silent,ai,movement,targeting,burn,glowing;
    private final int life;
    private final double perPlayer, radius;
    private final Map<Difficulty,Double> difficulty=new EnumMap<>(Difficulty.class);
    private final NamespacedKey loot;

    MobsProfile(ConfigurationSection s) {
        if(s.contains("attributes")) {
            ConfigurationSection list=section(s,"attributes");
            for(String id:list.getKeys(false)) {
                var entry=section(list,id);
                var a=key(Registry.ATTRIBUTE,id);
                var op=AttributeModifier.Operation.valueOf(upper(entry.getString("operation","ADD_NUMBER")));
                double min=number(entry,"min",0,-1e6,1e6);
                double max=number(entry,"max",min,min,1e6);
                if(entry.contains("value")) min=max=number(entry,"value",0,-1e6,1e6);
                attributes.add(new Modifier(a,op,min,max));
            }
        }
        if(s.contains("effects")) {
            var list=section(s,"effects");
            for(String id:list.getKeys(false)) {
                var entry=section(list,id);
                effects.add(new PotionEffect(key(Registry.MOB_EFFECT,id),PotionEffect.INFINITE_DURATION,
                        integer(entry,"level",1,1,256)-1,false,bool(entry,"particles",false)));
            }
        }
        if(s.contains("equipment")) {
            var list=section(s,"equipment");
            for(String slot:list.getKeys(false)) {
                var entry=section(list,slot);
                Material mat=material(required(entry,"item"));
                if(!mat.isItem() || mat.isAir()) throw new IllegalArgumentException("equipment 需要有效物品");
                Map<Enchantment,Integer> enchants=new HashMap<>();
                if(entry.contains("enchantments")) {
                    var en=section(entry,"enchantments");
                    for(String id:en.getKeys(false)) enchants.put(key(Registry.ENCHANTMENT,id),integer(en,id,1,1,255));
                }
                gear.put(EquipmentSlot.valueOf(upper(slot)),new Item(mat,integer(entry,"amount",1,1,mat.getMaxStackSize()),
                        Map.copyOf(enchants),(float)number(entry,"drop",0,0,1)));
            }
        }
        name=s.getString("name");
        visible=optional(s,"name-visible"); silent=optional(s,"silent"); ai=optional(s,"ai");
        movement=optional(s,"movement"); targeting=optional(s,"targeting"); burn=optional(s,"burn-in-sunlight"); glowing=optional(s,"glowing");
        life=integer(s,"lifetime-ticks",-1,-1,Integer.MAX_VALUE);
        perPlayer=number(s,"health-per-nearby-player",0,0,10000);
        radius=number(s,"player-radius",16,1,256);
        if(s.contains("difficulty-health-multiplier")) {
            var list=section(s,"difficulty-health-multiplier");
            for(String k:list.getKeys(false)) difficulty.put(Difficulty.valueOf(upper(k)),number(list,k,1,0.001,100));
        }
        loot=s.contains("loot-table")?NamespacedKey.fromString(required(s,"loot-table")):null;
        if(s.contains("loot-table") && (loot==null || Bukkit.getLootTable(loot)==null)) throw new IllegalArgumentException("未知战利品表 "+s.getString("loot-table"));
    }
    private static Boolean optional(ConfigurationSection s,String p) {return s.contains(p)?bool(s,p,false):null;}
    private static final Map<String,NamespacedKey> KEYS=new java.util.concurrent.ConcurrentHashMap<>();
    static NamespacedKey tag(String field) {
        if(field.startsWith("pending_") || field.startsWith("attr_"))return new NamespacedKey("worldcontrol","mob_"+field);
        return KEYS.computeIfAbsent(field,k->new NamespacedKey("worldcontrol","mob_"+k));
    }
    void apply(LivingEntity entity,String ruleId) {
        if(name!=null) entity.setCustomName(ChatColor.translateAlternateColorCodes('&',name));
        if(visible!=null) entity.setCustomNameVisible(visible);
        if(silent!=null) entity.setSilent(silent);
        if(ai!=null) entity.setAI(ai);
        if(glowing!=null) entity.setGlowing(glowing);
        if(burn!=null) {
            if(entity instanceof Zombie z) z.setShouldBurnInDay(burn);
            if(entity instanceof AbstractSkeleton a) a.setShouldBurnInDay(burn);
            if(entity instanceof Phantom p) p.setShouldBurnInDay(burn);
        }
        var pdc=entity.getPersistentDataContainer();
        if(movement!=null) {
            if(!movement) pdc.set(tag("immobile"),PersistentDataType.STRING,entity.getWorld().getName());
            else pdc.remove(tag("immobile"));
        }
        if(targeting!=null) {
            if(!targeting) pdc.set(tag("passive"),PersistentDataType.STRING,entity.getWorld().getName());
            else pdc.remove(tag("passive"));
        }
        if(loot!=null && entity instanceof Mob m) {
            LootTable table=Bukkit.getLootTable(loot);
            if(table!=null) m.setLootTable(table);
        }
        boolean maxChanged=false;
        for(Modifier m: attributes) {
            var attr=entity.getAttribute(m.attribute());
            if(attr==null) continue;
            NamespacedKey key=tag("attr_"+UUID.nameUUIDFromBytes((ruleId+"/"+m.attribute().getKey()).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            double value=m.min()==m.max()?m.min():ThreadLocalRandom.current().nextDouble(m.min(),m.max());
            if(attr.getModifier(key)!=null) attr.removeModifier(key);
            attr.addModifier(new AttributeModifier(key,value,m.operation()));
            maxChanged|=m.attribute().equals(Attribute.MAX_HEALTH);
        }
        for(PotionEffect effect:effects) entity.addPotionEffect(effect);
        EntityEquipment equipment=entity.getEquipment();
        if(equipment!=null) gear.forEach((slot,item)->{
            equipment.setItem(slot,item.stack(),true);
            equipment.setDropChance(slot,item.drop());
        });
        if(perPlayer!=0 || !difficulty.isEmpty()) {
            pdc.set(tag("scale_per_player"),PersistentDataType.DOUBLE,perPlayer);
            pdc.set(tag("scale_radius"),PersistentDataType.DOUBLE,radius);
            pdc.set(tag("scale_world"),PersistentDataType.STRING,entity.getWorld().getName());
            for(Difficulty d:Difficulty.values()) pdc.set(tag("scale_"+d.name().toLowerCase(Locale.ROOT)),PersistentDataType.DOUBLE,difficulty.getOrDefault(d,1d));
            scale(entity,true);
        } else if(maxChanged && entity.getAttribute(Attribute.MAX_HEALTH)!=null) {
            entity.setHealth(entity.getAttribute(Attribute.MAX_HEALTH).getValue());
        }
        if(life>=0) pdc.set(tag("expires"),PersistentDataType.LONG,System.currentTimeMillis()+life*50L);
    }
    static void scale(LivingEntity entity,boolean full) {
        var pdc=entity.getPersistentDataContainer();
        var attr=entity.getAttribute(Attribute.MAX_HEALTH);
        if(attr==null) return;
        double per=pdc.getOrDefault(tag("scale_per_player"),PersistentDataType.DOUBLE,0d);
        double radius=pdc.getOrDefault(tag("scale_radius"),PersistentDataType.DOUBLE,16d);
        double mult=pdc.getOrDefault(tag("scale_"+entity.getWorld().getDifficulty().name().toLowerCase(Locale.ROOT)),PersistentDataType.DOUBLE,1d);
        boolean here=entity.getWorld().getName().equals(pdc.get(tag("scale_world"),PersistentDataType.STRING));
        int players=here && per!=0 ? entity.getWorld().getNearbyPlayers(entity.getLocation(),radius).size():0;
        double factor=here ? mult-1 : 0;
        double bonus=here ? per*players : 0;
        var factorKey=tag("difficulty"); var bonusKey=tag("nearby");
        var f=attr.getModifier(factorKey); var b=attr.getModifier(bonusKey);
        if(!full && (f==null?0:f.getAmount())==factor && (b==null?0:b.getAmount())==bonus) return;
        double ratio=full?1:entity.getHealth()/Math.max(1,attr.getValue());
        if(f!=null) attr.removeModifier(factorKey);
        if(b!=null) attr.removeModifier(bonusKey);
        if(factor!=0) attr.addModifier(new AttributeModifier(factorKey,factor,AttributeModifier.Operation.MULTIPLY_SCALAR_1));
        if(bonus!=0) attr.addModifier(new AttributeModifier(bonusKey,bonus,AttributeModifier.Operation.ADD_NUMBER));
        entity.setHealth(Math.clamp(attr.getValue()*ratio,0,attr.getValue()));
    }
}

