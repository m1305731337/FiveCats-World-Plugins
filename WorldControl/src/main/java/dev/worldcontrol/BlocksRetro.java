package dev.worldcontrol;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.CommandSender;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitScheduler;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** A job holds at most one chunk snapshot and one 16-block-high slice of proposed edits. */
final class BlocksRetro {
    final Blocks owner;
    final Map<UUID,Job> jobs=new HashMap<>();
    BlocksRetro(Blocks owner) { this.owner=owner; }
    void stop() { jobs.clear(); }
    boolean command(CommandSender sender,String[] args) {
        if(args.length<1||args.length>2) { sender.sendMessage("/wc retro <世界> [规则ID|all|status|cancel]"); return true; }
        World world=Bukkit.getWorld(args[0]);
        if(world==null) { sender.sendMessage("找不到已加载世界 "+args[0]); return true; }
        Job current=jobs.get(world.getUID());
        String id=args.length>1?args[1]:"all";
        if(id.equalsIgnoreCase("status")) { sender.sendMessage(current==null?"该世界没有追溯任务":current.progress()); return true; }
        if(id.equalsIgnoreCase("cancel")) { jobs.remove(world.getUID()); sender.sendMessage(current==null?"没有运行中的任务":"已停止追溯，已经提交的修改保留。"); return true; }
        if(current!=null) { sender.sendMessage(current.progress()); return true; }
        Blocks.Rules state=owner.plugin.view(world.getName()).blocks();
        List<BlocksRule> rules=state.retro.stream().filter(r->id.equalsIgnoreCase("all")||r.id.equals(id)).toList();
        if(rules.isEmpty()) { sender.sendMessage("没有匹配的已启用 retro 规则。"); return true; }
        launch(sender,world,state,rules); return true;
    }
    void automatic(World w) {
        if(jobs.containsKey(w.getUID())) return;
        Blocks.Rules state=owner.plugin.view(w.getName()).blocks();
        List<BlocksRule> rules=state.retro.stream().filter(r->r.automatic).toList();
        if(!rules.isEmpty()) launch(Bukkit.getConsoleSender(),w,state,rules);
    }
    void launch(CommandSender sender,World w,Blocks.Rules state,List<BlocksRule> rules) {
        List<Long> coords=new ArrayList<>();
        for(Chunk chunk:w.getLoadedChunks()) {
            if(rules.stream().anyMatch(r->r.inRegion(chunk.getX(),chunk.getZ())&&(r.environment==null||r.environment==w.getEnvironment())))
                coords.add(Chunk.getChunkKey(chunk.getX(),chunk.getZ()));
        }
        Job j=new Job(sender,w,state,rules,coords);
        sender.sendMessage("追溯开始，候选已加载区块 "+coords.size()+"，规则 "+rules.size()+"。");
        jobs.put(w.getUID(),j); j.schedule(j::nextChunk);
    }
    record Edit(int x,int y,int z,BlockData expected) {}
    final class Job {
        final CommandSender sender;
        final UUID worldId;
        final String worldName;
        final World world;
        final long seed;
        final World.Environment environment;
        final List<Long> chunks;
        final List<BlocksRule> rules;
        final Blocks.Rules state;
        int chunkIndex=-1,ruleIndex,sectionY,endY,editsDone;
        long changed,completed,skipped,lastNotice;
        int cx,cz;
        BlocksRule currentRule;
        NamespacedKey marker;
        ChunkSnapshot snapshot;
        List<Edit> edits=List.of();
        Job(CommandSender sender,World world,Blocks.Rules state,List<BlocksRule> rules,List<Long> chunks) {
            this.sender=sender; this.world=world; this.worldId=world.getUID(); this.worldName=world.getName(); this.state=state;
            this.rules=rules; this.chunks=chunks; seed=world.getSeed(); environment=world.getEnvironment();
        }
        String progress() { return "追溯 "+world.getName()+"，区块 "+Math.max(0,Math.min(chunks.size(),chunkIndex))+"/"+chunks.size()
            +"，完成规则×区块 "+completed+"，替换 "+changed+"，跳过 "+skipped; }
        void schedule(Runnable task) {
            if(!owner.plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(owner.plugin,()->{
                if(jobs.get(worldId)!=this) return;
                if(Bukkit.getWorld(worldId)!=world || owner.plugin.view(world.getName()).blocks()!=state) { finish("世界卸载或规则已重载，任务停止"); return; }
                try { task.run(); } catch(RuntimeException ex) { fail(ex); }
            });
        }
        void finish(String message) { if(jobs.remove(worldId,this)) sender.sendMessage(message+"。"+progress()); }
        void fail(Throwable ex) {
            owner.plugin.getLogger().warning("追溯失败 "+world.getName()+": "+ex);
            finish("追溯失败 "+ex.getMessage());
        }
        void nextChunk() {
            snapshot=null; edits=List.of(); ruleIndex=0;
            if(++chunkIndex>=chunks.size()) { finish("追溯完成"); return; }
            long key=chunks.get(chunkIndex); cx=(int)key; cz=(int)(key>>32);
            if(System.nanoTime()-lastNotice>15_000_000_000L) { lastNotice=System.nanoTime(); sender.sendMessage(progress()); }
            nextRule();
        }
        void nextRule() {
            snapshot=null;
            if(!world.isChunkLoaded(cx,cz)) { skipped++; schedule(this::nextChunk); return; }
            Chunk chunk=world.getChunkAt(cx,cz);
            while(ruleIndex<rules.size()) {
                BlocksRule r=rules.get(ruleIndex++);
                if(!r.inRegion(cx,cz)||(r.environment!=null&&r.environment!=environment)) continue;
                String identity=UUID.nameUUIDFromBytes(r.id.getBytes(StandardCharsets.UTF_8)).toString();
                marker=new NamespacedKey(owner.plugin,"retro_"+identity);
                if(chunk.getPersistentDataContainer().has(marker,PersistentDataType.BYTE)) { skipped++; continue; }
                currentRule=r;
                sectionY=Math.max(world.getMinHeight(),r.y0); endY=Math.min(world.getMaxHeight()-1,r.y1);
                snapshot=chunk.getChunkSnapshot(false,r.needsBiome(),false,false);
                slice();
                return;
            }
            schedule(this::nextChunk);
        }
        void slice() {
            if(!world.isChunkLoaded(cx,cz)) { skipped++; schedule(this::nextChunk); return; }
            if(sectionY>endY) {
                world.getChunkAt(cx,cz).getPersistentDataContainer().set(marker,PersistentDataType.BYTE,(byte)1);
                completed++; schedule(this::nextRule); return;
            }
            int low=sectionY, high=Math.min(endY,(low|15));
            sectionY=high+1;
            BlocksRule rule=currentRule; ChunkSnapshot snap=snapshot;
            BukkitScheduler scheduler=Bukkit.getScheduler();
            scheduler.runTaskAsynchronously(owner.plugin,()->{
                try {
                    List<Edit> found=new ArrayList<>();
                    for(int y=low;y<=high;y++) for(int z=0;z<16;z++) for(int x=0;x<16;x++) {
                        Material type=snap.getBlockType(x,y,z);
                        if(!rule.types.contains(type)||type==rule.target || (rule.needsBiome()&&!rule.biome(snap.getBiome(x,y,z)))) continue;
                        int wx=(snap.getX()<<4)+x,wz=(snap.getZ()<<4)+z;
                        if(!rule.proximity.matches(worldName,wx,y,wz)) continue;
                        if(rule.chance<1) {
                            long h=BlocksGeneration.seed(seed^((long)y*0x9e3779b97f4a7c15L),rule.id,wx,wz);
                            if((h>>>11)*0x1.0p-53>=rule.chance) continue;
                        }
                        found.add(new Edit(wx,y,wz,snap.getBlockData(x,y,z)));
                    }
                    schedule(()->{ edits=found; editsDone=0; apply(); });
                } catch(RuntimeException ex) { schedule(()->fail(ex)); }
            });
        }
        void apply() {
            if(!world.isChunkLoaded(cx,cz)) { skipped++; schedule(this::nextChunk); return; }
            int stop=Math.min(editsDone+128,edits.size());
            while(editsDone<stop) {
                Edit edit=edits.get(editsDone++);
                Block block=world.getBlockAt(edit.x,edit.y,edit.z);
                if(!currentRule.proximity.matches(worldName,edit.x,edit.y,edit.z) || !block.getBlockData().equals(edit.expected) || (currentRule.skipTiles && block.getState(false) instanceof TileState)
                    || (currentRule.playerOnly&&!owner.marked(block))) continue;
                block.setType(currentRule.target,false);
                block.getChunk().getPersistentDataContainer().remove(owner.markKey(block)); changed++;
            }
            if(editsDone<edits.size()) schedule(this::apply);
            else { edits=List.of(); schedule(this::slice); }
        }
    }
}

