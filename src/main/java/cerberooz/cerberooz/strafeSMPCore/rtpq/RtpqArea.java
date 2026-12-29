package cerberooz.cerberooz.strafeSMPCore.rtpq;

import org.bukkit.configuration.ConfigurationSection;
import java.util.*;
import static cerberooz.cerberooz.strafeSMPCore.rtpq.RtpqZone.Point;

/** Immutable voxel selection with cached lookups and bounded particle samples. */
final class RtpqArea {
    static final int MAX_BLOCKS=32768;
    private final Point first,second; // Compact compatibility for existing corner-based zones only.
    private final Set<Point> blocks,removed;
    private final Set<Long> columns;
    private final Map<Long,Integer> removedColumns;
    private final Set<String> chunks;
    private final String world;
    private final RtpqAnimation.Bounds bounds;
    private final List<Point> anchors;
    private final long count;

    private RtpqArea(Point first,Point second,Set<Point> additions,Set<Point> exclusions) {
        this.first=first;this.second=second;
        world=first!=null?first.world():second!=null?second.world():additions.isEmpty()?null:additions.iterator().next().world();
        if(first!=null)validateWorld(first);if(second!=null)validateWorld(second);
        if(additions.size()>MAX_BLOCKS||exclusions.size()>MAX_BLOCKS)throw new IllegalArgumentException("Maximum of "+MAX_BLOCKS+" marked blocks or legacy exclusions per zone.");
        LinkedHashSet<Point> extra=new LinkedHashSet<>(),holes=new LinkedHashSet<>();
        for(Point p:exclusions){validateWorld(p);if(legacyContains(p.x(),p.y(),p.z()))holes.add(p);}
        for(Point p:additions){validateWorld(p);if(legacyContains(p.x(),p.y(),p.z()))holes.remove(p);else extra.add(p);}
        blocks=Collections.unmodifiableSet(extra);removed=Collections.unmodifiableSet(holes);
        count=legacyCount()-removed.size()+blocks.size();
        int x0=Integer.MAX_VALUE,y0=Integer.MAX_VALUE,z0=Integer.MAX_VALUE,x1=Integer.MIN_VALUE,y1=Integer.MIN_VALUE,z1=Integer.MIN_VALUE;
        if(hasLegacy()){x0=Math.min(first.x(),second.x());y0=Math.min(first.y(),second.y());z0=Math.min(first.z(),second.z());x1=Math.max(first.x(),second.x());y1=Math.max(first.y(),second.y());z1=Math.max(first.z(),second.z());}
        Set<Long> cols=new HashSet<>();Map<Long,Integer> holesByColumn=new HashMap<>();Set<String> indexed=new HashSet<>();
        for(Point p:blocks){x0=Math.min(x0,p.x());y0=Math.min(y0,p.y());z0=Math.min(z0,p.z());x1=Math.max(x1,p.x());y1=Math.max(y1,p.y());z1=Math.max(z1,p.z());cols.add(column(p.x(),p.z()));indexed.add(chunk(p.x(),p.z()));}
        if(x0!=Integer.MAX_VALUE&&((long)x1-x0>=128||(long)y1-y0>=128||(long)z1-z0>=128))throw new IllegalArgumentException("Queue zones may span at most 128 blocks per axis.");
        bounds=x0==Integer.MAX_VALUE?null:new RtpqAnimation.Bounds(x0,x1+1d,y0,y1+1d,z0,z1+1d);
        if(hasLegacy())for(int x=Math.min(first.x(),second.x())>>4;x<=(Math.max(first.x(),second.x())>>4);x++)for(int z=Math.min(first.z(),second.z())>>4;z<=(Math.max(first.z(),second.z())>>4);z++)indexed.add(world+":"+x+":"+z);
        for(Point p:removed)holesByColumn.merge(column(p.x(),p.z()),1,Integer::sum);
        columns=Set.copyOf(cols);removedColumns=Map.copyOf(holesByColumn);chunks=Set.copyOf(indexed);
        List<Point> sample=new ArrayList<>();int i=0,stride=Math.max(1,(blocks.size()+255)/256);
        for(Point p:blocks)if(i++%stride==0)sample.add(p);
        long volume=legacyCount();
        if(volume>0){for(i=0;i<256;i++){Point p=legacyPoint(i*(volume-1)/255);if(!removed.contains(p))sample.add(p);}if(sample.isEmpty()&&count>0)for(long n=0;n<volume;n++){Point p=legacyPoint(n);if(!removed.contains(p)){sample.add(p);break;}}}
        anchors=List.copyOf(sample);

    }
    static RtpqArea empty(){return new RtpqArea(null,null,Set.of(),Set.of());}
    private void validateWorld(Point p){if(p.world()==null||p.world().isBlank()||!Objects.equals(world,p.world()))throw new IllegalArgumentException("All zone blocks must be in the same world.");}
    String world(){return world;}long count(){return count;}boolean isEmpty(){return count==0;}
    boolean hasLegacy(){return first!=null&&second!=null;}
    Set<Point> blocks(){return blocks;}Set<Point> removed(){return removed;}
    Set<String> chunks(){return chunks;}RtpqAnimation.Bounds bounds(){return bounds;}
    private static long column(int x,int z){return ((long)x<<32)^(z&0xffffffffL);}
    private String chunk(int x,int z){return world+":"+(x>>4)+":"+(z>>4);}
    boolean contains(double x,double y,double z){
        if(count==0||bounds==null||x<bounds.minX()||x>=bounds.maxX()||y<bounds.minY()||y>=bounds.maxY()||z<bounds.minZ()||z>=bounds.maxZ())return false;
        Point p=new Point(world,(int)Math.floor(x),(int)Math.floor(y),(int)Math.floor(z));
        return blocks.contains(p)||(legacyContains(p.x(),p.y(),p.z())&&!removed.contains(p));
    }
    boolean contains(Point p){return Objects.equals(world,p.world())&&contains(p.x(),p.y(),p.z());}
    boolean containsColumn(int x,int z){return columns.contains(column(x,z))||(hasLegacy()&&x>=Math.min(first.x(),second.x())&&x<=Math.max(first.x(),second.x())&&z>=Math.min(first.z(),second.z())&&z<=Math.max(first.z(),second.z())&&removedColumns.getOrDefault(column(x,z),0)<Math.abs(first.y()-second.y())+1);}
    private boolean legacyContains(int x,int y,int z){return hasLegacy()&&x>=Math.min(first.x(),second.x())&&x<=Math.max(first.x(),second.x())&&y>=Math.min(first.y(),second.y())&&y<=Math.max(first.y(),second.y())&&z>=Math.min(first.z(),second.z())&&z<=Math.max(first.z(),second.z());}
    private long legacyCount(){return hasLegacy()?(Math.abs((long)first.x()-second.x())+1)*(Math.abs((long)first.y()-second.y())+1)*(Math.abs((long)first.z()-second.z())+1):0;}
    private Point legacyPoint(long index){int dy=Math.abs(first.y()-second.y())+1,dz=Math.abs(first.z()-second.z())+1;return new Point(world,Math.min(first.x(),second.x())+(int)(index/(dy*dz)),Math.min(first.y(),second.y())+(int)(index/dz%dy),Math.min(first.z(),second.z())+(int)(index%dz));}
    RtpqArea add(Point p){if(world!=null)validateWorld(p);if(contains(p))return this;Set<Point> a=new LinkedHashSet<>(blocks),r=new LinkedHashSet<>(removed);if(legacyContains(p.x(),p.y(),p.z()))r.remove(p);else a.add(p);return new RtpqArea(first,second,a,r);}
    RtpqArea remove(Point p){if(!contains(p))return this;Set<Point> a=new LinkedHashSet<>(blocks),r=new LinkedHashSet<>(removed);a.remove(p);if(legacyContains(p.x(),p.y(),p.z()))r.add(p);return new RtpqArea(first,second,a,r);}
    RtpqArea corner(int which,Point p){return new RtpqArea(which==1?p:first,which==2?p:second,blocks,removed);}
    boolean legacyCorner(Point p){return (p.equals(first)||p.equals(second))&&contains(p);}
    boolean overlaps(RtpqArea other){
        if(isEmpty()||other.isEmpty()||!Objects.equals(world,other.world)||bounds.maxX()<=other.bounds.minX()||bounds.minX()>=other.bounds.maxX()||bounds.maxY()<=other.bounds.minY()||bounds.minY()>=other.bounds.maxY()||bounds.maxZ()<=other.bounds.minZ()||bounds.minZ()>=other.bounds.maxZ())return false;
        for(Point p:blocks)if(other.contains(p))return true;for(Point p:other.blocks)if(contains(p))return true;
        if(!hasLegacy()||!other.hasLegacy())return false;
        int x0=Math.max(Math.min(first.x(),second.x()),Math.min(other.first.x(),other.second.x())),x1=Math.min(Math.max(first.x(),second.x()),Math.max(other.first.x(),other.second.x()));
        int y0=Math.max(Math.min(first.y(),second.y()),Math.min(other.first.y(),other.second.y())),y1=Math.min(Math.max(first.y(),second.y()),Math.max(other.first.y(),other.second.y()));
        int z0=Math.max(Math.min(first.z(),second.z()),Math.min(other.first.z(),other.second.z())),z1=Math.min(Math.max(first.z(),second.z()),Math.max(other.first.z(),other.second.z()));
        if(x0>x1||y0>y1||z0>z1)return false;
        if((long)(x1-x0+1)*(y1-y0+1)*(z1-z0+1)>removed.size()+other.removed.size())return true;
        for(int x=x0;x<=x1;x++)for(int y=y0;y<=y1;y++)for(int z=z0;z<=z1;z++)if(contains(x,y,z)&&other.contains(x,y,z))return true;
        return false;
    }
    /** Project a shared animation point into the actual selection, preserving holes and separate layers. */
    RtpqAnimation.Point project(double x,double y,double z){
        if(contains(x,y,z))return new RtpqAnimation.Point(x,y,z);
        double bx=0,by=0,bz=0,distance=Double.POSITIVE_INFINITY;
        if(hasLegacy()){
            var b=RtpqAnimation.Bounds.ofLegacy(first,second);double px=clamp(x,b.minX()+.05,b.maxX()-.05),py=clamp(y,b.minY()+.05,b.maxY()-.05),pz=clamp(z,b.minZ()+.05,b.maxZ()-.05);
            if(contains(px,py,pz))return new RtpqAnimation.Point(px,py,pz);
        }
        for(Point p:anchors){double px=clamp(x,p.x()+.05,p.x()+.95),py=clamp(y,p.y()+.05,p.y()+.95),pz=clamp(z,p.z()+.05,p.z()+.95),d=(px-x)*(px-x)+(py-y)*(py-y)+(pz-z)*(pz-z);if(d<distance){distance=d;bx=px;by=py;bz=pz;}}
        return Double.isFinite(distance)?new RtpqAnimation.Point(bx,by,bz):null;
    }
    private static double clamp(double value,double min,double max){return Math.max(min,Math.min(max,value));}
    void write(ConfigurationSection c){c.set("corner-1",first==null?null:first.encode());c.set("corner-2",second==null?null:second.encode());c.set("blocks",blocks.stream().map(Point::encode).toList());c.set("removed-blocks",removed.isEmpty()?null:removed.stream().map(Point::encode).toList());}
    static RtpqArea read(ConfigurationSection c){return new RtpqArea(c.contains("corner-1")?Point.parse(c.getString("corner-1")):null,c.contains("corner-2")?Point.parse(c.getString("corner-2")):null,readPoints(c,"blocks"),readPoints(c,"removed-blocks"));}
    private static Set<Point> readPoints(ConfigurationSection c,String key){if(c.contains(key)&&!c.isList(key))throw new IllegalArgumentException("RTPQ "+key+" must be a list of world,x,y,z coordinates.");List<String> values=c.getStringList(key);if(values.size()>MAX_BLOCKS)throw new IllegalArgumentException("Too many RTPQ "+key);Set<Point> result=new LinkedHashSet<>();for(String value:values)result.add(Point.parse(value));return result;}
    @Override public boolean equals(Object value){return value instanceof RtpqArea a&&Objects.equals(first,a.first)&&Objects.equals(second,a.second)&&blocks.equals(a.blocks)&&removed.equals(a.removed);}
    @Override public int hashCode(){return Objects.hash(first,second,blocks,removed);}
}
