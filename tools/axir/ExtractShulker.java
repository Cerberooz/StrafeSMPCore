import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;

/** Offline only, using Mojang's 1.21.11 client mappings. No Minecraft client process or GL context. */
class ExtractShulker {
    static Object field(Object o,String name)throws Exception{Field f=o.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(o);}
    public static void main(String[] args)throws Exception{
        Object layer=Class.forName("hfb").getMethod("e").invoke(null);
        Object root=layer.getClass().getMethod("a").invoke(layer);
        StringJoiner parts=new StringJoiner(",","[","]");
        for(var entry:((Map<?,?>)field(root,"n")).entrySet()){
            Object part=entry.getValue();StringJoiner quads=new StringJoiner(",","[","]");
            for(Object cube:(List<?>)field(part,"m"))for(Object polygon:(Object[])field(cube,"a")){
                if(polygon==null)continue;
                StringJoiner vertices=new StringJoiner(",","[","]");
                for(Object v:(Object[])field(polygon,"a")){
                    StringJoiner values=new StringJoiner(",","[","]");
                    for(String key:List.of("b","c","d","e","f"))values.add(field(v,key).toString());
                    vertices.add(values.toString());
                }quads.add(vertices.toString());
            }
            parts.add("{\"part\":\""+entry.getKey()+"\",\"offset\":["+field(part,"b")+","+field(part,"c")+","+field(part,"d")+"],\"quads\":"+quads+"}");
        }
        Files.writeString(Path.of(args[0]),parts.toString());
        System.out.println("Extracted native closed shulker model vertices and UVs.");
    }
}
