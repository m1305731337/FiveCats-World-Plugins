package dev.worldcontrol;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.scheduler.BukkitTask;

/** Adds actual random ticks, including for saplings before their first visible growth event. */
final class BlocksSpeed {
    final Blocks owner;
    BukkitTask clock;
    int generation;
    BlocksSpeed(Blocks owner) { this.owner=owner; }
    record Plan(World world,Blocks.Rules rules,long[] chunks,int minY,int maxY,double samples,int budget) {}
    void start() {
        clock=Bukkit.getScheduler().runTaskTimerAsynchronously(owner.plugin,()->{
            if(owner.plugin.isEnabled()) Bukkit.getScheduler().runTask(owner.plugin,this::plan);
        },20L,20L);
    }
    void stop() { generation++; if(clock!=null) clock.cancel(); }
    void plan() {
        int token=++generation;
        List<Plan> plans=new ArrayList<>();
        for(World w:Bukkit.getWorlds()) {
            Blocks.Rules rules=owner.plugin.view(w.getName()).blocks();
            if(rules.maxRate<=1||w.getPlayers().isEmpty()) continue;
            Integer vanilla=w.getGameRuleValue(GameRules.RANDOM_TICK_SPEED);
            if(vanilla==null||vanilla<=0) continue;
            int lo=w.getMaxHeight(),hi=w.getMinHeight(),budget=1;
            for(List<BlocksRule> chain:rules.kinds.get(BlocksRule.Kind.GROWTH).byMaterial.values()) for(BlocksRule r:chain) {
                if(r.rate<=1 || (r.environment!=null&&r.environment!=w.getEnvironment())) continue;
                lo=Math.min(lo,r.y0); hi=Math.max(hi,r.y1); budget=Math.max(budget,r.extraBudget);
            }
            lo=Math.max(lo,w.getMinHeight()); hi=Math.min(hi,w.getMaxHeight()-1);
            if(lo>hi) continue;
            long[] active=Arrays.stream(w.getLoadedChunks()).filter(c->c.getLoadLevel()==Chunk.LoadLevel.ENTITY_TICKING).mapToLong(Chunk::getChunkKey).toArray();
            if(active.length==0) continue;
            double desired=(rules.maxRate-1)*vanilla*active.length*((hi-lo+1)/16.0);
            plans.add(new Plan(w,rules,active,lo,hi,desired,budget));
        }
        if(!plans.isEmpty()) tick(plans,token,20);
    }
    void tick(List<Plan> plans,int token,int left) {
        if(token!=generation||left<=0) return;
        ThreadLocalRandom rng=ThreadLocalRandom.current();
        for(Plan p:plans) {
            if(owner.plugin.view(p.world.getName()).blocks()!=p.rules || Bukkit.getWorld(p.world.getUID())!=p.world) continue;
            int draws=(int)Math.min(p.budget,Math.floor(p.samples+rng.nextDouble()));
            Blocks.Index index=p.rules.kinds.get(BlocksRule.Kind.GROWTH);
            for(int i=0;i<draws;i++) {
                long chunk=p.chunks[rng.nextInt(p.chunks.length)];
                int cx=(int)chunk,cz=(int)(chunk>>32);
                if(!p.world.isChunkLoaded(cx,cz)) continue;
                Block b=p.world.getBlockAt((cx<<4)+rng.nextInt(16),rng.nextInt(p.minY,p.maxY+1),(cz<<4)+rng.nextInt(16));
                BlocksRule r=p.rules.match(index,b,b.getType(),null);
                if(r!=null && r.rate>1 && rng.nextDouble()*(p.rules.maxRate-1)<r.rate-1) b.randomTick();
            }
        }
        if(left>1) Bukkit.getScheduler().runTask(owner.plugin,()->tick(plans,token,left-1));
    }
}

