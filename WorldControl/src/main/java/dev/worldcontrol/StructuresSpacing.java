package dev.worldcontrol;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.World;
import org.bukkit.generator.structure.Structure;

/** Compares vanilla candidate origins without loading chunks or depending on the order chunks were explored. */
final class StructuresSpacing {
    private record Key(UUID world,String type) {}
    private record Spread(Object placement,int spacing) {}
    private record Model(List<Spread> spreads, List<Object> rings, boolean fallback) {}
    private final Map<Key,Model> models=new ConcurrentHashMap<>();
    private final Access access;
    StructuresSpacing() {
        Access found;
        try {found=new Access();} catch(ReflectiveOperationException | LinkageError ex){found=null;}
        access=found;
    }
    void clear(World w) {models.keySet().removeIf(k->k.world().equals(w.getUID()));}
    void prepare(World w,Structure structure) {
        if(access!=null) models.computeIfAbsent(new Key(w.getUID(),org.bukkit.Registry.STRUCTURE.getKeyOrThrow(structure).toString()),key->access.model(w,structure));
    }
    boolean allows(World w,Structure structure,long worldSeed,long rankSeed,int cx,int cz,int distance) {
        if(distance<=1) return true;
        if(access==null) return Structures.eligible(rankSeed,cx,cz,distance);
        Model m=models.get(new Key(w.getUID(),org.bukkit.Registry.STRUCTURE.getKeyOrThrow(structure).toString()));
        if(m==null) return false;
        if(m.fallback() || m.spreads().stream().anyMatch(s->distance/s.spacing()>16)) return Structures.eligible(rankSeed,cx,cz,distance);
        double rank=Structures.draw(rankSeed,cx,929,cz);
        try {
            for(Spread p:m.spreads()) {
                int n=p.spacing();
                for(int i=Math.floorDiv(cx-distance+1,n);i<=Math.floorDiv(cx+distance-1,n);i++)
                    for(int j=Math.floorDiv(cz-distance+1,n);j<=Math.floorDiv(cz+distance-1,n);j++) {
                        Object pos=access.potential.invoke(p.placement(),worldSeed,i*n,j*n);
                        if(loses(access.x.getInt(pos),access.z.getInt(pos),cx,cz,distance,rankSeed,rank)) return false;
                    }
            }
            for(Object pos:m.rings()) if(loses(access.x.getInt(pos),access.z.getInt(pos),cx,cz,distance,rankSeed,rank)) return false;
            return true;
        } catch(ReflectiveOperationException ex) {return false;}
    }
    private static boolean loses(int x,int z,int cx,int cz,int distance,long seed,double rank) {
        if(x==cx && z==cz) return false;
        long dx=(long)x-cx,dz=(long)z-cz;
        if(dx*dx+dz*dz>=(long)distance*distance) return false;
        double other=Structures.draw(seed,x,929,z);
        return other>rank || (other==rank && (x<cx || (x==cx && z<cz)));
    }
    private static final class Access {
        final Class<?> spread,ring;
        final Method handle,chunks,state,holder,placements,ringPositions,spacing,potential;
        final Field x,z;
        Access() throws ReflectiveOperationException {
            String prefix="net.minecraft.world.level.levelgen.structure.placement.";
            spread=Class.forName(prefix+"RandomSpreadStructurePlacement");ring=Class.forName(prefix+"ConcentricRingsStructurePlacement");
            Class<?> generator=Class.forName("net.minecraft.world.level.chunk.ChunkGeneratorStructureState");
            handle=Class.forName("org.bukkit.craftbukkit.CraftWorld").getMethod("getHandle");
            chunks=Class.forName("net.minecraft.server.level.ServerLevel").getMethod("getChunkSource");
            state=Class.forName("net.minecraft.server.level.ServerChunkCache").getMethod("getGeneratorState");
            holder=Class.forName("org.bukkit.craftbukkit.generator.structure.CraftStructure").getMethod("bukkitToMinecraftHolder",Structure.class);
            placements=generator.getMethod("getPlacementsForStructure",Class.forName("net.minecraft.core.Holder"));
            ringPositions=generator.getMethod("getRingPositionsFor",ring);
            spacing=spread.getMethod("spacing");potential=spread.getMethod("getPotentialStructureChunk",long.class,int.class,int.class);
            Class<?> pos=Class.forName("net.minecraft.world.level.ChunkPos");x=pos.getField("x");z=pos.getField("z");
        }
        Model model(World w,Structure s) {
            try {
                Object generator=state.invoke(chunks.invoke(handle.invoke(w)));
                List<?> values=(List<?>)placements.invoke(generator,holder.invoke(null,s));
                List<Spread> random=new ArrayList<>(); List<Object> rings=new ArrayList<>();
                for(Object p:values) {
                    if(spread.isInstance(p)) random.add(new Spread(p,(Integer)spacing.invoke(p)));
                    else if(ring.isInstance(p)) {
                        Object v=ringPositions.invoke(generator,p); if(v instanceof List<?> positions) rings.addAll(positions);
                    } else return new Model(List.of(),List.of(),true);
                }
                return new Model(List.copyOf(random),List.copyOf(rings),random.isEmpty()&&rings.isEmpty());
            } catch(ReflectiveOperationException | RuntimeException ex){return new Model(List.of(),List.of(),true);}
        }
    }
}
