package dev.worldcontrol;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.generator.*;
import java.util.*;
import static dev.worldcontrol.BlocksRule.Kind.REPLACE;

/** All decoration reads and writes use the world's LimitedRegion on its generation thread. */
final class BlocksGeneration extends BlockPopulator {
    final WorldControl plugin;
    BlocksGeneration(WorldControl plugin) { this.plugin=plugin; }
    @Override public void populate(WorldInfo world,Random random,int cx,int cz,LimitedRegion region) {
        Blocks.Rules s=plugin.view(world.getName()).blocks();
        Blocks.Index replace=s.kinds.get(REPLACE);
        if(replace==null && s.veins.isEmpty()) return;
        int x0=cx<<4,z0=cz<<4, floor=world.getMinHeight(),ceil=world.getMaxHeight()-1;
        World.Environment env=world.getEnvironment();
        boolean debug=plugin.debugging();
        if(replace!=null) {
            int lo=Math.max(floor,s.generatedMin),hi=Math.min(ceil,s.generatedMax);
            for(int y=lo;y<=hi;y++) for(int z=z0;z<z0+16;z++) for(int x=x0;x<x0+16;x++) {
                List<BlocksRule> candidates=replace.get(region.getType(x,y,z));
                for(BlocksRule r:candidates) {
                    if(!r.context(y,env)||(r.needsBiome()&&!r.biome(region.getBiome(x,y,z))) || !r.proximity.matches(world.getName(),x,y,z)) continue;
                    if(random.nextDouble()<r.chance && !discard(r,region,random,x,y,z)) {
                        region.setType(x,y,z,r.target);
                        if(debug) plugin.hit(world.getName(),x,y,z,r.id,"replace "+r.target);
                    }
                    break;
                }
            }
        }
        for(BlocksRule r:s.veins) {
            if(r.environment!=null && r.environment!=env) continue;
            int lo=Math.max(floor,r.y0),hi=Math.min(ceil,r.y1);
            if(lo>hi) continue;
            // Independent stream: changing an unrelated rule does not shift the center of an existing vein.
            Random stream=new Random(seed(world.getSeed(),r.id,cx,cz));
            for(int i=0;i<r.count;i++) {
                int y=height(r,lo,hi,stream);
                if(y<lo || stream.nextDouble()>=r.chance) continue;
                int x=x0+stream.nextInt(16),z=z0+stream.nextInt(16);
                cluster(r,region,stream,x,y,z,lo,hi,x0,z0,world.getName());
            }
        }
    }
    static long seed(long seed,String id,int x,int z) {
        long hash=0xcbf29ce484222325L;
        for(int i=0;i<id.length();i++) hash=(hash^id.charAt(i))*0x100000001b3L;
        long value=seed^hash^((long)x*341873128712L)^((long)z*132897987541L);
        value=(value^(value>>>30))*0xbf58476d1ce4e5b9L;
        return (value^(value>>>27))*0x94d049bb133111ebL;
    }
    private static int height(BlocksRule r,int lo,int hi,Random random) {
        int width=hi-lo+1;
        return switch(r.shape) {
            case UNIFORM -> lo+random.nextInt(width);
            case TRIANGLE -> lo+(random.nextInt(width)+random.nextInt(width))/2;
            case CUSTOM -> {
                double sum=0;
                for(BlocksRule.Band b:r.bands) {
                    int overlap=Math.max(0,Math.min(hi,b.max())-Math.max(lo,b.min())+1);
                    sum+=overlap*b.weight();
                }
                if(sum==0) yield lo-1;
                double pos=random.nextDouble()*sum;
                int chosen=lo;
                for(BlocksRule.Band b:r.bands) {
                    int bottom=Math.max(lo,b.min()),span=Math.max(0,Math.min(hi,b.max())-bottom+1);
                    pos-=span*b.weight();
                    if(pos<0) { chosen=bottom+random.nextInt(span); break; }
                }
                yield chosen;
            }
        };
    }
    private static final int[] DX={1,-1,0,0,0,0}, DY={0,0,1,-1,0,0}, DZ={0,0,0,0,1,-1};
    private record Pos(int x,int y,int z){}
    private static void cluster(BlocksRule r,LimitedRegion region,Random random,int x,int y,int z,int lo,int hi,int x0,int z0,String world) {
        List<Pos> frontier=new ArrayList<>(); Set<Pos> seen=new HashSet<>();
        Pos start=new Pos(x,y,z); frontier.add(start); seen.add(start);
        int placed=0;
        while(!frontier.isEmpty() && placed<r.size) {
            int pick=random.nextInt(frontier.size());
            Pos p=frontier.get(pick);
            frontier.set(pick,frontier.getLast()); frontier.removeLast();
            if(!r.types.contains(region.getType(p.x,p.y,p.z)) || (r.needsBiome()&&!r.biome(region.getBiome(p.x,p.y,p.z)))
              || !r.proximity.matches(world,p.x,p.y,p.z) || discard(r,region,random,p.x,p.y,p.z)) continue;
            region.setType(p.x,p.y,p.z,r.target); placed++;
            for(int d=0;d<6;d++) {
                int nx=p.x+DX[d],ny=p.y+DY[d],nz=p.z+DZ[d];
                if(nx<x0||nx>=x0+16||nz<z0||nz>=z0+16||ny<lo||ny>hi) continue;
                Pos next=new Pos(nx,ny,nz);
                if(seen.add(next)) frontier.add(next);
            }
        }
    }
    private static boolean discard(BlocksRule r,LimitedRegion region,Random random,int x,int y,int z) {
        if(r.discard==0 || random.nextDouble()>=r.discard) return false;
        for(int d=0;d<6;d++) {
            int nx=x+DX[d],ny=y+DY[d],nz=z+DZ[d];
            if(region.isInRegion(nx,ny,nz)&&region.getType(nx,ny,nz).isAir()) return true;
        }
        return false;
    }
}

