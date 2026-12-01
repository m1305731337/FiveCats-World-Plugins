package dev.worldcontrol;

import org.bukkit.*;
import java.util.Comparator;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.*;
import org.bukkit.block.data.*;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.*;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import static dev.worldcontrol.BlocksRule.Kind.*;
import static dev.worldcontrol.BlocksRule.Action.*;

public final class Blocks implements Listener {
    static final class Index {
        final List<BlocksRule> any;
        final EnumMap<Material,List<BlocksRule>> byMaterial=new EnumMap<>(Material.class);
        Index(List<BlocksRule> items) {
            List<BlocksRule> reverse=new ArrayList<>(items);
            Collections.reverse(reverse);
            Comparator<BlocksRule> comparator=Comparator.comparing((BlocksRule r)->r.global)
                .thenComparing(r->!r.needsBiome()).thenComparing(r->r.types.isEmpty());
            reverse.sort(comparator);
            any=ordered(reverse.stream().filter(r->r.types.isEmpty()).toList(),comparator);
            Set<Material> keys=EnumSet.noneOf(Material.class);
            items.forEach(r->keys.addAll(r.types));
            for(Material m:keys) byMaterial.put(m,ordered(reverse.stream().filter(r->r.types.isEmpty()||r.types.contains(m)).toList(),comparator));
        }
        private static List<BlocksRule> ordered(List<BlocksRule> rules,Comparator<BlocksRule> ranks) {
            List<BlocksRule> out=new ArrayList<>();
            for(int start=0;start<rules.size();) {
                int end=start+1;
                while(end<rules.size()&&ranks.compare(rules.get(start),rules.get(end))==0) end++;
                for(int i=end-1;i>=start;i--) if(rules.get(i).exclusive) out.add(rules.get(i));
                for(int i=start;i<end;i++) if(!rules.get(i).exclusive) out.add(rules.get(i));
                start=end;
            }
            return List.copyOf(out);
        }
        List<BlocksRule> get(Material m) { return byMaterial.getOrDefault(m,any); }
    }
    public static final class Rules {
        final Map<BlocksRule.Kind,Index> kinds;
        final Map<BlocksRule.Action,Index> updates;
        final List<BlocksRule> veins, retro;
        final int generatedMin, generatedMax;
        final boolean tracksPlaced;
        final double maxRate;
        Rules(List<BlocksRule> rules) {
            EnumMap<BlocksRule.Kind,List<BlocksRule>> groups=new EnumMap<>(BlocksRule.Kind.class);
            EnumMap<BlocksRule.Action,List<BlocksRule>> actions=new EnumMap<>(BlocksRule.Action.class);
            for(BlocksRule rule:rules) {
                groups.computeIfAbsent(rule.kind,k->new ArrayList<>()).add(rule);
                if(rule.kind==UPDATE) actions.computeIfAbsent(rule.action,k->new ArrayList<>()).add(rule);
            }
            EnumMap<BlocksRule.Kind,Index> built=new EnumMap<>(BlocksRule.Kind.class);
            groups.forEach((k,rows)->built.put(k,new Index(rows)));
            EnumMap<BlocksRule.Action,Index> builtActions=new EnumMap<>(BlocksRule.Action.class);
            actions.forEach((k,rows)->builtActions.put(k,new Index(rows)));
            kinds=Collections.unmodifiableMap(built); updates=Collections.unmodifiableMap(builtActions);
            veins=List.copyOf(groups.getOrDefault(VEIN,List.of()));
            retro=List.copyOf(groups.getOrDefault(RETRO,List.of()));
            tracksPlaced=retro.stream().anyMatch(r->r.playerOnly);
            generatedMin=groups.getOrDefault(REPLACE,List.of()).stream().mapToInt(r->r.y0).min().orElse(Integer.MAX_VALUE);
            generatedMax=groups.getOrDefault(REPLACE,List.of()).stream().mapToInt(r->r.y1).max().orElse(Integer.MIN_VALUE);
            maxRate=groups.getOrDefault(BlocksRule.Kind.GROWTH,List.of()).stream().mapToDouble(r->r.rate).max().orElse(1);
        }
        BlocksRule match(Index index,Block block,Material type,Player player) {
            if(index==null) return null;
            for(BlocksRule r:index.get(type)) if(r.at(block)&&r.permitsPlayer(player)) return r;
            return null;
        }
    }
    public static Rules compile(List<Spec> specs) {
        List<BlocksRule> rules=new ArrayList<>();
        for(Spec s:specs) {
            try { rules.add(new BlocksRule(s)); }
            catch(RuntimeException ex) { throw new IllegalArgumentException("blocks."+s.id()+" — "+ex.getMessage(),ex); }
        }
        return new Rules(rules);
    }
    final WorldControl plugin;
    private final BlocksGeneration generator;
    private final BlocksRetro retro;
    private final BlocksSpeed speed;
    Blocks(WorldControl plugin) {
        this.plugin=plugin;
        generator=new BlocksGeneration(plugin);
        retro=new BlocksRetro(this);
        speed=new BlocksSpeed(this);
    }
    public void start() {
        for(World w:Bukkit.getWorlds()) attach(w);
        speed.start();
    }
    public void afterReload() { retro.stop(); for(World w:Bukkit.getWorlds()) retro.automatic(w); }
    @EventHandler public void worldLoad(WorldLoadEvent e) { retro.automatic(e.getWorld()); }
    public void stop() {
        for(World w:Bukkit.getWorlds()) w.getPopulators().remove(generator);
        speed.stop();
        retro.stop();
    }
    public boolean retro(CommandSender sender,String[] args) { return retro.command(sender,args); }
    private void attach(World world) { if(!world.getPopulators().contains(generator)) world.getPopulators().add(generator); }
    @EventHandler public void worldInit(WorldInitEvent event) { attach(event.getWorld()); }
    Rules rules(Block b) { return plugin.view(b.getWorld().getName()).blocks(); }
    void trace(Block b,BlocksRule r,String action) { if(plugin.debugging()) plugin.hit(b.getWorld().getName(),b.getX(),b.getY(),b.getZ(),r.id,action); }
    private static boolean exempt(BlocksRule r,Block b) {
        return !r.bases.isEmpty() && b.getY()+1<b.getWorld().getMaxHeight() && r.bases.contains(b.getRelative(BlockFace.UP).getType());
    }
    private boolean veto(Block b,Material type,BlocksRule.Action action,BlocksRule.Action parent,BlocksRule.Direction direction) {
        Rules settings=rules(b);
        Index idx=settings.updates.get(action);
        BlocksRule r=updateRule(idx,b,type,direction);
        if(r==null && parent!=null) r=updateRule(settings.updates.get(parent),b,type,direction);
        if(r==null) return false;
        boolean blocked=!r.allow&&!exempt(r,b);
        if(plugin.debugging()) trace(b,r,action+(blocked?" DENY":" ALLOW"));
        return blocked;
    }
    private static BlocksRule updateRule(Index idx,Block b,Material type,BlocksRule.Direction dir) {
        if(idx!=null) for(BlocksRule r:idx.get(type)) if((r.direction==BlocksRule.Direction.ANY||r.direction==dir)&&r.at(b)) return r;
        return null;
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void physics(BlockPhysicsEvent e) {
        Block b=e.getBlock();
        Index index=rules(b).updates.get(PHYSICS);
        if(index==null) return;
        BlocksRule r=updateRule(index,b,b.getType(),null);
        if(r!=null) {
            if(!r.allow && !exempt(r,b)) { e.setCancelled(true); trace(b,r,"physics DENY"); }
            else trace(b,r,"physics ALLOW");
        }
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void gravity(EntityChangeBlockEvent e) {
        if(e.getEntity() instanceof FallingBlock f && veto(e.getBlock(),f.getBlockData().getMaterial(),FALLING,PHYSICS,null)) e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST)
    public void redstone(BlockRedstoneEvent e) {
        Block b=e.getBlock();
        if(rules(b).updates.isEmpty()) return;
        if(veto(b,b.getType(),REDSTONE,PHYSICS,null)) e.setNewCurrent(e.getOldCurrent());
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void flow(BlockFromToEvent e) {
        Block b=e.getBlock();
        if(!rules(b).updates.containsKey(FLUID_FLOW)) return;
        Material type=b.getType();
        if(type!=Material.WATER && type!=Material.LAVA) {
            Fluid fluid=b.getWorld().getFluidData(b.getX(),b.getY(),b.getZ()).getFluidType();
            if(fluid==Fluid.WATER || fluid==Fluid.FLOWING_WATER) type=Material.WATER;
            else if(fluid==Fluid.LAVA || fluid==Fluid.FLOWING_LAVA) type=Material.LAVA;
            else return;
        }
        if(veto(b,type,FLUID_FLOW,null,e.getFace().getModY()==0?BlocksRule.Direction.HORIZONTAL:BlocksRule.Direction.VERTICAL)) e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void source(FluidLevelChangeEvent e) {
        Block b=e.getBlock();
        if(!rules(b).updates.containsKey(FLUID_SOURCE)) return;
        if(e.getNewData() instanceof Levelled next && next.getLevel()==0 && b.getBlockData() instanceof Levelled old && old.getLevel()!=0
            &&veto(b,next.getMaterial(),FLUID_SOURCE,null,null)) e.setCancelled(true);
    }
    private static boolean mixture(Material t) {
        return t==Material.OBSIDIAN||t==Material.COBBLESTONE||t==Material.STONE||t==Material.BASALT;
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void form(BlockFormEvent e) {
        if(e instanceof BlockSpreadEvent) return;
        Material type=e.getNewState().getType();
        if(veto(e.getBlock(),type,mixture(type)?FLUID_MIX:FORMATION,null,null)) e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void spread(BlockSpreadEvent e) {
        Block b=e.getSource(); Material target=e.getNewState().getType();
        if(veto(b,b.getType(),SPREAD,BlocksRule.Action.GROWTH,null)
            || (b.getType()==Material.BUDDING_AMETHYST&&veto(e.getBlock(),target,FORMATION,null,null))) { e.setCancelled(true); return; }
        BlocksRule r=growth(b,b.getType());
        if(r==null && b.getType()!=target) r=growth(e.getBlock(),target);
        if(r!=null&&!allowGrow(r,e.getBlock(),e.getNewState(),r.rate<1 && fromBoneMeal())) e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void leaves(LeavesDecayEvent e) {
        if(veto(e.getBlock(),e.getBlock().getType(),LEAVES_DECAY,BlocksRule.Action.GROWTH,null)) e.setCancelled(true);
    }
    private BlocksRule growth(Block block,Material type) {
        Rules settings=rules(block);
        return settings.match(settings.kinds.get(BlocksRule.Kind.GROWTH),block,type,null);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void grow(BlockGrowEvent e) {
        if(e instanceof BlockFormEvent) return;
        Block block=e.getBlock(); Material type=e.getNewState().getType();
        if(rules(block).updates.isEmpty() && !rules(block).kinds.containsKey(BlocksRule.Kind.GROWTH)) return;
        if(veto(block,type,BlocksRule.Action.GROWTH,null,null)) { e.setCancelled(true); return; }
        BlocksRule rule=growth(block,type);
        if(isAmethyst(type) && veto(block,type,FORMATION,null,null)) { e.setCancelled(true); return; }
        if(rule==null && isAmethyst(type)) {
            for(BlockFace face:SIDES) {
                int x=block.getX()+face.getModX(), y=block.getY()+face.getModY(), z=block.getZ()+face.getModZ();
                if(y<block.getWorld().getMinHeight()||y>=block.getWorld().getMaxHeight()||!block.getWorld().isChunkLoaded(x>>4,z>>4)) continue;
                Block base=block.getWorld().getBlockAt(x,y,z);
                if(base.getType()==Material.BUDDING_AMETHYST) { rule=growth(base,base.getType()); break; }
            }
        }
        if(rule!=null&&!allowGrow(rule,block,e.getNewState(),rule.rate<1 && fromBoneMeal())) e.setCancelled(true);
    }
    private static final BlockFace[] SIDES={BlockFace.NORTH,BlockFace.SOUTH,BlockFace.EAST,BlockFace.WEST,BlockFace.UP,BlockFace.DOWN};
    private static boolean isAmethyst(Material type) {
        return type==Material.SMALL_AMETHYST_BUD||type==Material.MEDIUM_AMETHYST_BUD||type==Material.LARGE_AMETHYST_BUD||type==Material.AMETHYST_CLUSTER;
    }
    private static final StackWalker CALLER=StackWalker.getInstance();
    private static boolean fromBoneMeal() {
        // Paper exposes the same BlockGrowEvent for natural and bone-meal crops.
        return CALLER.walk(frames->frames.anyMatch(f->f.getClassName().equals("net.minecraft.world.item.BoneMealItem")));
    }
    private boolean allowGrow(BlocksRule r,Block block,BlockState state,boolean boneMeal) {
        if(!boneMeal && r.rate<1 && ThreadLocalRandom.current().nextDouble()>=r.rate) { trace(block,r,"growth rate DENY"); return false; }
        if(!columnFits(block,state.getType(),r.height)) { trace(block,r,"height DENY"); return false; }
        int cap=boneMeal?Math.min(r.age,r.boneAge):r.age;
        if(cap!=Integer.MAX_VALUE && state.getBlockData() instanceof Ageable age && age.getAge()>cap) {
            if(block.getType()==state.getType() && block.getBlockData() instanceof Ageable current && current.getAge()>=cap) return false;
            age.setAge(cap); state.setBlockData(age);
        }
        return true;
    }
    private static boolean columnFits(Block b,Material type,int max) {
        if(max==Integer.MAX_VALUE || b.getType()==type) return true;
        int height=1;
        for(int y=b.getY()-1;y>=b.getWorld().getMinHeight()&&height<=max;y--) {
            if(b.getWorld().getBlockAt(b.getX(),y,b.getZ()).getType()!=type) break;
            height++;
        }
        return height<=max;
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void tree(StructureGrowEvent e) {
        if(e.isFromBonemeal()) return; // BlockFertilizeEvent follows; draw its probability only once.
        Block block=e.getLocation().getBlock();
        if(veto(block,block.getType(),BlocksRule.Action.GROWTH,null,null)) { e.setCancelled(true); return; }
        BlocksRule r=growth(block,block.getType());
        if(r!=null && r.rate<1 && ThreadLocalRandom.current().nextDouble()>=r.rate) { trace(block,r,"tree growth DENY"); e.setCancelled(true); }
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void fertilize(BlockFertilizeEvent e) {
        Block source=e.getBlock();
        if(!rules(source).kinds.containsKey(BlocksRule.Kind.GROWTH)) return;
        int proposed=e.getBlocks().size();
        BlocksRule root=growth(source,source.getType());
        if(root!=null&&(!root.bone||ThreadLocalRandom.current().nextDouble()>=root.boneChance)) {
            e.setCancelled(true); trace(source,root,"bonemeal DENY"); return;
        }
        for(Iterator<BlockState> it=e.getBlocks().iterator();it.hasNext();) {
            BlockState state=it.next();
            BlocksRule rule=growth(state.getBlock(),state.getType());
            if(rule==null) rule=root;
            if(rule!=null && (!rule.bone || !allowGrow(rule,state.getBlock(),state,true))) it.remove();
        }
        if(proposed>0 && e.getBlocks().isEmpty()) e.setCancelled(true);
    }
    private boolean playerVeto(BlocksRule.Kind kind,Block block,Player player) {
        Rules s=rules(block); Index index=s.kinds.get(kind); if(index==null) return false;
        BlocksRule r=s.match(index,block,block.getType(),player);
        if(r==null) return false;
        if(plugin.debugging()) trace(block,r,kind+(r.allow?" ALLOW":" DENY")); return !r.allow;
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void place(BlockPlaceEvent e) {
        if(e instanceof BlockMultiPlaceEvent multi) {
            for(BlockState s:multi.getReplacedBlockStates()) if(playerVeto(PLACE,s.getBlock(),e.getPlayer())) { e.setCancelled(true); return; }
        } else if(playerVeto(PLACE,e.getBlockPlaced(),e.getPlayer())) e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void destroy(BlockBreakEvent e) { if(playerVeto(BREAK,e.getBlock(),e.getPlayer())) e.setCancelled(true); }
    @EventHandler(priority=EventPriority.LOWEST)
    public void use(PlayerInteractEvent e) {
        Block b=e.getClickedBlock();
        if(e.getAction()==org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK && b!=null && e.useInteractedBlock()!=Event.Result.DENY && playerVeto(INTERACT,b,e.getPlayer()))
            e.setUseInteractedBlock(Event.Result.DENY);
    }
    private String cause(Entity entity) {
        if(entity instanceof Projectile p) {
            ProjectileSource shooter=p.getShooter();
            if(shooter instanceof Ghast) return "GHAST";
            if(shooter instanceof Wither) return "WITHER";
        }
        return entity.getType().name();
    }
    private void explode(List<Block> blocks,String cause) {
        if(blocks.isEmpty()) return;
        Index idx=rules(blocks.getFirst()).kinds.get(EXPLOSION);
        if(idx==null) return;
        blocks.removeIf(b->{
            for(BlocksRule r:idx.get(b.getType())) if(r.at(b)&&(r.explosions.isEmpty()||r.explosions.contains(cause))) {
                if(plugin.debugging()) trace(b,r,"explosion "+cause+(r.allow?" ALLOW":" DENY"));
                return !r.allow;
            }
            return false;
        });
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void explode(EntityExplodeEvent e) { explode(e.blockList(),cause(e.getEntity())); }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void explode(BlockExplodeEvent e) { explode(e.blockList(),e.getExplodedBlockState().getType().name()); }
    private boolean piston(List<Block> blocks,String kind) {
        for(Block b:blocks) {
            Rules s=rules(b);
            BlocksRule r=s.match(s.kinds.get(PISTON),b,b.getType(),null);
            if(r!=null&&!r.allow) { trace(b,r,"piston "+kind+" DENY"); return true; }
        }
        return false;
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void push(BlockPistonExtendEvent e) { if(piston(e.getBlocks(),"push")) e.setCancelled(true); }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void pull(BlockPistonRetractEvent e) { if(piston(e.getBlocks(),"pull")) e.setCancelled(true); }

    NamespacedKey markKey(Block b) {
        int offset=((b.getY()-b.getWorld().getMinHeight())<<8) | ((b.getZ()&15)<<4) | (b.getX()&15);
        return new NamespacedKey(plugin,"placed_"+Integer.toString(offset,36));
    }
    boolean marked(Block b) {
        String type=b.getChunk().getPersistentDataContainer().get(markKey(b),PersistentDataType.STRING);
        return b.getType().name().equals(type);
    }
    private void mark(Block b,Material type) {
        if(!rules(b).tracksPlaced) return;
        PersistentDataContainer data=b.getChunk().getPersistentDataContainer();
        if(type==null) data.remove(markKey(b)); else data.set(markKey(b),PersistentDataType.STRING,type.name());
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void placed(BlockPlaceEvent e) {
        if(!e.canBuild()||!rules(e.getBlock()).tracksPlaced) return;
        if(e instanceof BlockMultiPlaceEvent multi) for(BlockState s:multi.getReplacedBlockStates()) mark(s.getBlock(),s.getBlock().getType());
        else mark(e.getBlockPlaced(),e.getBlockPlaced().getType());
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void broken(BlockBreakEvent e) { mark(e.getBlock(),null); }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void bombed(EntityExplodeEvent e) { if(rules(e.getLocation().getBlock()).tracksPlaced) for(Block b:e.blockList()) mark(b,null); }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void bombed(BlockExplodeEvent e) { if(rules(e.getBlock()).tracksPlaced) for(Block b:e.blockList()) mark(b,null); }
    private void moved(List<Block> blocks,BlockFace direction) {
        if(blocks.isEmpty()||!rules(blocks.getFirst()).tracksPlaced) return;
        Map<Block,Material> moved=new HashMap<>();
        for(Block b:blocks) if(marked(b)) moved.put(b.getRelative(direction),b.getType());
        for(Block b:blocks) { mark(b,null); mark(b.getRelative(direction),null); }
        moved.forEach(this::mark);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void pushed(BlockPistonExtendEvent e) { moved(e.getBlocks(),e.getDirection()); }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void pulled(BlockPistonRetractEvent e) { moved(e.getBlocks(),e.getDirection()); }
}

