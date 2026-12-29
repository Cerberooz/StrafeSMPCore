package cerberooz.cerberooz.strafeSMPCore.rtpq;

import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import java.util.*;

record RtpqZone(String id,boolean enabled,boolean markersVisible,RtpqArea area,int interval,int effectSeconds,RtpqAnimation effect,List<Target> targets) {
    record Point(String world,int x,int y,int z) {
        static Point at(Location location){return new Point(location.getWorld().getName(),location.getBlockX(),location.getBlockY(),location.getBlockZ());}
        String encode(){return world+","+x+","+y+","+z;}
        static Point parse(String text){String[] p=text.split(",");if(p.length!=4)throw new IllegalArgumentException("Block must be world,x,y,z");return new Point(p[0],Integer.parseInt(p[1]),Integer.parseInt(p[2]),Integer.parseInt(p[3]));}
    }
    record Target(String world,int minX,int maxX,int minZ,int maxZ,List<String> regions,List<String> excluded) {
        Target {
            if(world==null||world.isBlank()||world.length()>128||minX>maxX||minZ>maxZ||Math.abs((long)minX)>29_999_000||Math.abs((long)maxX)>29_999_000||Math.abs((long)minZ)>29_999_000||Math.abs((long)maxZ)>29_999_000)
                throw new IllegalArgumentException("Invalid world or coordinate bounds (min must not exceed max).");
            regions=names(regions);excluded=names(excluded);
        }
        private static List<String> names(List<String> values){if(values.size()>64)throw new IllegalArgumentException("At most 64 region names per list.");return values.stream().map(String::trim).filter(s->!s.isBlank()).distinct().toList();}
        boolean bounds(int x,int z){return x>=minX&&x<=maxX&&z>=minZ&&z<=maxZ;}
    }
    RtpqZone {
        if(!id.matches("[a-z0-9_-]{1,32}"))throw new IllegalArgumentException("Zone IDs use 1-32 lowercase letters, numbers, _ or -.");
        if(interval<5||interval>86400||effectSeconds<0||effectSeconds>10||effectSeconds>=interval)throw new IllegalArgumentException("Interval: 5-86400 seconds; animation: 0-10 seconds, shorter than interval.");
        targets=List.copyOf(targets);if(targets.size()>32)throw new IllegalArgumentException("At most 32 destination worlds per zone.");
        Objects.requireNonNull(area);Objects.requireNonNull(effect);
    }
    static RtpqZone fresh(String id){return new RtpqZone(id,true,true,RtpqArea.empty(),60,3,RtpqAnimation.defaults(),List.of());}
    boolean ready(){return enabled&&!area.isEmpty()&&!targets.isEmpty();}
    boolean contains(Location l){return l!=null&&l.getWorld()!=null&&Objects.equals(area.world(),l.getWorld().getName())&&contains(l.getX(),l.getY(),l.getZ());}
    boolean contains(double x,double y,double z){return area.contains(x,y,z);}
    boolean overlaps(RtpqZone other){return area.overlaps(other.area);}
    RtpqZone corner(int which,Point point){return selection(area.corner(which,point));}
    RtpqZone selection(RtpqArea value){return new RtpqZone(id,enabled,markersVisible,value,interval,effectSeconds,effect,targets);}
    RtpqZone visibility(boolean visible){return new RtpqZone(id,enabled,visible,area,interval,effectSeconds,effect,targets);}
    RtpqZone add(Point point){return selection(area.add(point));}
    RtpqZone remove(Point point){return selection(area.remove(point));}
    RtpqZone settings(boolean on,int seconds,int animation,RtpqAnimation style){return new RtpqZone(id,on,markersVisible,area,seconds,animation,style,targets);}
    RtpqZone targets(List<Target> list){return new RtpqZone(id,enabled,markersVisible,area,interval,effectSeconds,effect,list);}
    void write(ConfigurationSection c) {
        c.set("enabled",enabled);c.set("markers-visible",markersVisible);area.write(c);c.set("interval-seconds",interval);c.set("effect-seconds",effectSeconds);c.set("effect",null);effect.write(c.createSection("animation"));
        c.set("destinations",null);for(int i=0;i<targets.size();i++){Target t=targets.get(i);var s=c.createSection("destinations."+i);s.set("world",t.world);s.set("min-x",t.minX);s.set("max-x",t.maxX);s.set("min-z",t.minZ);s.set("max-z",t.maxZ);s.set("regions",t.regions);s.set("excluded-regions",t.excluded);}
    }
    static RtpqZone read(String id,ConfigurationSection c) {
        List<Target> targets=new ArrayList<>();var d=c.getConfigurationSection("destinations");
        if(d!=null)for(String key:d.getKeys(false)){var t=d.getConfigurationSection(key);if(t==null)throw new IllegalArgumentException("Invalid destination "+key);targets.add(new Target(t.getString("world",""),t.getInt("min-x",-5000),t.getInt("max-x",5000),t.getInt("min-z",-5000),t.getInt("max-z",5000),t.getStringList("regions"),t.getStringList("excluded-regions")));}
        var animation=c.getConfigurationSection("animation");
        return new RtpqZone(id,c.getBoolean("enabled",true),c.getBoolean("markers-visible",true),RtpqArea.read(c),c.getInt("interval-seconds",60),c.getInt("effect-seconds",3),animation==null?RtpqAnimation.legacy(c.getString("effect","CHERRY_SWIRL")):RtpqAnimation.read(animation),targets);
    }
}
