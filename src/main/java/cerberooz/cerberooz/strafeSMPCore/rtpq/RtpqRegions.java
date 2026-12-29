package cerberooz.cerberooz.strafeSMPCore.rtpq;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.managers.RegionManager;
import org.bukkit.World;
import java.util.*;

/** WorldGuard is optional unless a destination specifies region constraints. */
final class RtpqRegions {
    record Rect(int minX,int maxX,int minZ,int maxZ) {}
    record Area(RegionManager manager,List<String> included,List<String> excluded,List<Rect> sampling) {
        boolean permits(int x,int y,int z) {
            if(manager==null)return included.isEmpty()&&excluded.isEmpty();
            BlockVector3 point=BlockVector3.at(x,y,z);
            for(String id:excluded){var region=manager.getRegion(id);if(region==null||region.contains(point))return false;}
            return included.isEmpty()||included.stream().anyMatch(id->{var r=manager.getRegion(id);return r!=null&&r.contains(point);});
        }
    }
    static Area resolve(World world,RtpqZone.Target target,boolean available) {
        if(target.regions().isEmpty()&&target.excluded().isEmpty())return new Area(null,List.of(),List.of(),List.of(new Rect(target.minX(),target.maxX(),target.minZ(),target.maxZ())));
        if(!available)return null;
        RegionManager manager=WorldGuard.getInstance().getPlatform().getRegionContainer().get(BukkitAdapter.adapt(world));if(manager==null)return null;
        for(String id:target.excluded())if(manager.getRegion(id)==null)return null;
        List<Rect> rectangles=new ArrayList<>();
        if(target.regions().isEmpty())rectangles.add(new Rect(target.minX(),target.maxX(),target.minZ(),target.maxZ()));
        for(String id:target.regions()){
            var region=manager.getRegion(id);if(region==null)return null;
            int minX=Math.max(target.minX(),region.getMinimumPoint().x()),maxX=Math.min(target.maxX(),region.getMaximumPoint().x()),minZ=Math.max(target.minZ(),region.getMinimumPoint().z()),maxZ=Math.min(target.maxZ(),region.getMaximumPoint().z());
            if(minX<=maxX&&minZ<=maxZ)rectangles.add(new Rect(minX,maxX,minZ,maxZ));
        }
        return rectangles.isEmpty()?null:new Area(manager,target.regions(),target.excluded(),List.copyOf(rectangles));
    }
}
