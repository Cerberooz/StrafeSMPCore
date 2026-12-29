package cerberooz.cerberooz.strafeSMPCore.rtpq;

import org.bukkit.*;
import org.bukkit.block.data.BlockData;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.ItemStack;
import java.util.*;
import java.util.function.Function;

/** Shape and particle are independent. One deterministic geometry is generated for the entire selection. */
record RtpqAnimation(Shape shape, Particle particle, int color, int endColor, float size,
                     String blockData, Material item, float power, int duration, int delay) {
    enum Shape { SWIRL, SPIRAL, HELIX, VORTEX, RINGS, STORM }
    record Point(double x,double y,double z) {}
    record Bounds(double minX,double maxX,double minY,double maxY,double minZ,double maxZ) {
        static Bounds of(RtpqZone zone) {
            return zone.area().bounds();
        }
        static Bounds ofLegacy(RtpqZone.Point a,RtpqZone.Point b){
            return new Bounds(Math.min(a.x(),b.x()),Math.max(a.x(),b.x())+1d,Math.min(a.y(),b.y()),Math.max(a.y(),b.y())+1d,Math.min(a.z(),b.z()),Math.max(a.z(),b.z())+1d);
        }
        Point center(){return new Point((minX+maxX)/2,(minY+maxY)/2,(minZ+maxZ)/2);}
    }
    RtpqAnimation {
        Objects.requireNonNull(shape);Objects.requireNonNull(particle);Objects.requireNonNull(item);
        if(color<0||color>0xffffff||endColor<0||endColor>0xffffff)throw new IllegalArgumentException("Colors must be six-digit RGB hex values.");
        if(!Float.isFinite(size)||size<.01||size>4)throw new IllegalArgumentException("Particle size must be 0.01–4.");
        if(!Float.isFinite(power)||power<0||power>4)throw new IllegalArgumentException("Particle power must be 0–4.");
        if(duration<1||duration>200||delay<0||delay>200)throw new IllegalArgumentException("Particle duration: 1–200 ticks; delay: 0–200 ticks.");
        if(blockData==null||blockData.isBlank()||blockData.length()>512)throw new IllegalArgumentException("Enter valid block data, for example minecraft:cherry_leaves.");
        if(item==Material.AIR||item==Material.CAVE_AIR||item==Material.VOID_AIR)throw new IllegalArgumentException("Particle item must be a non-air item material.");
    }
    static RtpqAnimation defaults(){return new RtpqAnimation(Shape.SWIRL,Particle.CHERRY_LEAVES,0xffb7d5,0x8defff,1.2f,"minecraft:cherry_leaves",Material.PINK_PETALS,1f,20,0);}
    static RtpqAnimation legacy(String name) {
        var a=defaults();return switch(name.toUpperCase(Locale.ROOT)) {
            case "CHERRY_SWIRL"->a;
            case "SOUL_HELIX"->a.shape(Shape.HELIX).particle(Particle.SOUL);
            case "END_SPIRAL"->a.shape(Shape.SPIRAL).particle(Particle.END_ROD);
            case "FLAME_VORTEX"->a.shape(Shape.VORTEX).particle(Particle.FLAME);
            case "ENCHANT_RINGS"->a.shape(Shape.RINGS).particle(Particle.ENCHANT);
            case "PORTAL_STORM"->a.shape(Shape.STORM).particle(Particle.REVERSE_PORTAL);
            default->throw new IllegalArgumentException("Unknown legacy RTPQ effect: "+name);
        };
    }
    RtpqAnimation shape(Shape value){return new RtpqAnimation(value,particle,color,endColor,size,blockData,item,power,duration,delay);}
    RtpqAnimation particle(Particle value){return new RtpqAnimation(shape,value,color,endColor,size,blockData,item,power,duration,delay);}
    static Particle parseParticle(String name){return Particle.valueOf(name.trim().replaceFirst("(?i)^minecraft:","").toUpperCase(Locale.ROOT));}
    RtpqAnimation data(String key,String value) {
        value(key); // Reject unknown options before building a replacement.
        return new RtpqAnimation(shape,particle,key.equals("color")?hex(value):color,key.equals("end-color")?hex(value):endColor,
            key.equals("size")?Float.parseFloat(value):size,key.equals("block")?value:blockData,
            key.equals("item")?Objects.requireNonNull(Material.matchMaterial(value),"Unknown item material"):item,
            key.equals("power")?Float.parseFloat(value):power,key.equals("duration")?Integer.parseInt(value):duration,key.equals("delay")?Integer.parseInt(value):delay);
    }
    static int hex(String text){String clean=text.replaceFirst("^(#|0[xX])","");if(!clean.matches("[0-9a-fA-F]{6}"))throw new IllegalArgumentException("Use a six-digit hex color, such as FFB7D5.");return Integer.parseInt(clean,16);}
    String value(String key){return switch(key){case "color"->String.format("%06X",color);case "end-color"->String.format("%06X",endColor);case "size"->Float.toString(size);case "block"->blockData;case "item"->item.name();case "power"->Float.toString(power);case "duration"->Integer.toString(duration);case "delay"->Integer.toString(delay);default->throw new IllegalArgumentException("Unknown particle data option: "+key);};}
    void write(ConfigurationSection c){c.set("shape",shape.name());c.set("particle",particle.name());c.set("color",value("color"));c.set("end-color",value("end-color"));c.set("size",size);c.set("block",blockData);c.set("item",item.name());c.set("power",power);c.set("duration",duration);c.set("delay",delay);}
    static RtpqAnimation read(ConfigurationSection c) {
        RtpqAnimation a=defaults().shape(Shape.valueOf(c.getString("shape","SWIRL").toUpperCase(Locale.ROOT))).particle(parseParticle(c.getString("particle","CHERRY_LEAVES")));
        for(String key:List.of("color","end-color","size","block","item","power","duration","delay"))if(c.contains(key))a=a.data(key,c.getString(key));return a;
    }
    void validateData(){if(particle.getDataType()==BlockData.class)Bukkit.createBlockData(blockData);if(particle.getDataType()==ItemStack.class&&!item.isItem())throw new IllegalArgumentException("Choose an item material for ITEM particles.");}
    /** Prepare static particle data once per group animation, never once per point. */
    Function<Location,Object> prepare(Location center) {
        Class<?> type=particle.getDataType();Object data;
        Color from=Color.fromRGB(color),to=Color.fromRGB(endColor);
        if(type==Void.class)data=null;
        else if(type==Particle.DustTransition.class)data=new Particle.DustTransition(from,to,size);
        else if(type==Particle.DustOptions.class)data=new Particle.DustOptions(from,size);
        else if(type==Color.class)data=from;
        else if(type==BlockData.class)data=Bukkit.createBlockData(blockData);
        else if(type==ItemStack.class)data=new ItemStack(item);
        else if(type==Float.class)data=power;
        else if(type==Integer.class)data=delay;
        else if(type==Particle.Spell.class)data=new Particle.Spell(from,power);
        else if(type==Particle.Trail.class)data=new Particle.Trail(center.clone(),from,duration);
        else if(type==Vibration.class)data=new Vibration(new Vibration.Destination.BlockDestination(center.clone()),duration);
        else throw new IllegalArgumentException("Unsupported particle data type: "+type.getSimpleName());
        return ignored->data;
    }
    /** Count depends only on the zone size, never the number or positions of participants. */
    List<Point> points(Bounds b,double seconds) {
        Point center=b.center();double rx=Math.max(.1,(b.maxX-b.minX)/2-.15),rz=Math.max(.1,(b.maxZ-b.minZ)/2-.15),height=Math.max(.1,b.maxY-b.minY-.3);
        int count=Math.max(32,Math.min(96,(int)Math.ceil((rx+rz)*8)));List<Point> points=new ArrayList<>(count);
        for(int i=0;i<count;i++) {
            double u=(double)i/count,angle,radius=1,y;
            switch(shape) {
                case SWIRL->{angle=seconds*2.8+u*Math.PI*4;radius=.65+.30*Math.sin(u*Math.PI+seconds*.8);y=fraction(u+seconds*.3);}
                case SPIRAL->{angle=seconds*2+u*Math.PI*6;radius=.1+.9*u;y=.15+.7*u;}
                case HELIX->{double strand=i%2,along=(double)(i/2)/Math.max(1,count/2-1);angle=seconds*2.5+along*Math.PI*4+strand*Math.PI;y=along;}
                case VORTEX->{y=u;radius=.15+.85*y;angle=seconds*4+u*Math.PI*6;}
                case RINGS->{int ring=i%3;angle=seconds*(ring%2==0?1.5:-1.5)+(double)(i/3)/Math.ceil(count/3d)*Math.PI*2;y=.15+ring*.35;radius=.9;}
                case STORM->{double spin=fraction(i*.61803398875+seconds*.15);angle=seconds*2.2+spin*Math.PI*2;radius=.25+.75*fraction(i*.754877666+seconds*.09);y=fraction(i*.56984029-seconds*.4);}
                default->throw new IllegalStateException();
            }
            points.add(new Point(center.x+Math.cos(angle)*rx*radius,b.minY+.15+y*height,center.z+Math.sin(angle)*rz*radius));
        }
        return List.copyOf(points);
    }
    List<Point> points(RtpqArea area,double seconds){
        if(area.isEmpty())return List.of();
        return points(area.bounds(),seconds).stream().map(p->area.project(p.x(),p.y(),p.z())).filter(Objects::nonNull).toList();
    }
    private static double fraction(double value){return value-Math.floor(value);}
}
