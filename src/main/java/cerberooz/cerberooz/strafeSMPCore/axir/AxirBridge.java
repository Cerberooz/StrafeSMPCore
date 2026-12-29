package cerberooz.cerberooz.strafeSMPCore.axir;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import java.lang.reflect.Method;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** AxIR 3.x adapter. All JDBC access runs on AxIR's own serial queue (including H2's shared connection). */
final class AxirBridge implements AutoCloseable {
    record Identity(UUID uuid,String name) { }
    record Backup(int id, UUID uuid,String name,String category,long time,String cause,String world,int storageId) { }
    record Page(List<Backup> rows,int total,int page) { }
    record Loaded(Backup backup,ItemStack[] items) { }
    private final Plugin dependency;
    private final Object database,queue;
    private final Method connection,submit,save,getBackup,resolveName;
    private final AtomicInteger pending = new AtomicInteger();
    private volatile boolean closed;
    private volatile boolean ready;
    private final int maxBytes;
    private static final String COLUMNS="SELECT b.id,u.uuid,u.name,r.reason,b.time,b.cause,w.name,b.inventoryId FROM axir_backups b JOIN axir_users u ON b.userId=u.id JOIN axir_reasons r ON b.reasonId=r.id LEFT JOIN axir_worlds w ON b.worldId=w.id ";

    AxirBridge(Plugin dependency,int maxBytes) throws Exception {
        this(dependency,backend(dependency),maxBytes);
    }
    private static Object[] backend(Plugin dependency)throws Exception{
        if(!dependency.getPluginMeta().getVersion().startsWith("3."))throw new IllegalStateException("Unsupported AxInventoryRestore major version");
        Class<?> api=Class.forName("com.artillexstudios.axinventoryrestore.AxInventoryRestore",true,dependency.getClass().getClassLoader());
        return new Object[]{api.getMethod("getDatabase").invoke(null),api.getMethod("getThreadedQueue").invoke(null)};
    }
    AxirBridge(Plugin dependency,Object[] backend,int maxBytes)throws Exception{
        this.dependency=dependency;this.maxBytes=maxBytes;database=backend[0];queue=backend[1];
        if(database==null||queue==null)throw new IllegalStateException("AxInventoryRestore is not ready");
        connection=database.getClass().getMethod("getConnection");
        submit=queue.getClass().getMethod("submit",Runnable.class);
        save=database.getClass().getMethod("saveInventory",ItemStack[].class,Player.class,String.class,String.class);
        getBackup=database.getClass().getMethod("getItemsFromBackup",int.class);
        resolveName=database.getClass().getMethod("getUUID",String.class);
        // Read-only capability/schema check; never migrate AxIR's tables.
        enqueue(()->{try(Connection c=connection();PreparedStatement s=c.prepareStatement(COLUMNS+"WHERE 1=0")){s.setQueryTimeout(5);s.executeQuery().close();}return null;}).whenComplete((v,e)->{ready=e==null;if(e!=null)dependency.getLogger().warning("Strafe AXIR adapter schema check failed; Discord interface will remain unavailable: "+e.getMessage());});
    }
    private boolean dependencyAvailable(){return !closed&&dependency.isEnabled();}
    boolean available(){return ready&&dependencyAvailable();}
    private Connection connection() throws Exception {
        Connection c=(Connection)connection.invoke(database);if(c==null)throw new SQLException("AxIR connection unavailable");return c;
    }
    <T> CompletableFuture<T> enqueue(Work<T> work) {
        CompletableFuture<T> result=new CompletableFuture<>();
        if(!dependencyAvailable()){result.completeExceptionally(new IllegalStateException("AxIR unavailable"));return result;}
        if(pending.incrementAndGet()>64){pending.decrementAndGet();result.completeExceptionally(new IllegalStateException("AxIR busy"));return result;}
        try{submit.invoke(queue,(Runnable)()->{try{if(!result.isDone()&&dependencyAvailable())result.complete(work.run());else result.completeExceptionally(new IllegalStateException("AxIR disabled"));}catch(Exception|LinkageError e){result.completeExceptionally(e);}finally{pending.decrementAndGet();}});}catch(Exception e){pending.decrementAndGet();result.completeExceptionally(e);}
        return result.orTimeout(15,TimeUnit.SECONDS);
    }
    @FunctionalInterface interface Work<T>{T run() throws Exception;}
    CompletableFuture<Identity> resolve(String name){return enqueue(()->{
        if(name==null||name.isBlank()||name.length()>64)throw new IllegalArgumentException("Invalid player name");
        String input=name.trim();
        UUID id=null;try{id=UUID.fromString(input);}catch(IllegalArgumentException ignored){}
        // Match /axir view exactly: explicit UUID first, otherwise AxIR's own name resolver.
        // Duplicate historical names intentionally follow AxIR's selection, never merge identities.
        if(id==null)id=(UUID)resolveName.invoke(database,input);
        if(id==null)throw new PlayerNotFound();
        try(Connection c=connection();PreparedStatement s=c.prepareStatement("SELECT uuid,name FROM axir_users WHERE uuid=? LIMIT 1")){
            s.setQueryTimeout(5);s.setString(1,id.toString());try(ResultSet r=s.executeQuery()){
                if(!r.next())throw new PlayerNotFound();
                return new Identity(UUID.fromString(r.getString(1)),r.getString(2));
            }
        }
    });}
    static final class PlayerNotFound extends IllegalArgumentException{PlayerNotFound(){super("Player not found in AxInventoryRestore");}}
    CompletableFuture<Map<String,Integer>> categories(UUID player){return enqueue(()->{
        Map<String,Integer> values=new LinkedHashMap<>();int total=0;
        try(Connection c=connection();PreparedStatement s=c.prepareStatement("SELECT r.reason,COUNT(*) FROM axir_backups b JOIN axir_users u ON b.userId=u.id JOIN axir_reasons r ON b.reasonId=r.id WHERE u.uuid=? AND r.reason<>'ENDER_CHEST' GROUP BY r.reason ORDER BY r.reason")){
            s.setQueryTimeout(5);s.setString(1,player.toString());try(ResultSet r=s.executeQuery()){while(r.next()){values.put(r.getString(1),r.getInt(2));total+=r.getInt(2);}}
        }Map<String,Integer> all=new LinkedHashMap<>();all.put("ALL",total);all.putAll(values);return Map.copyOf(all);
    });}
    CompletableFuture<Page> page(UUID player,String category,int page){return enqueue(()->{
        if(page<0||page>100000)throw new IllegalArgumentException("Invalid page");
        String filter=" WHERE u.uuid=? AND r.reason<>'ENDER_CHEST'"+(category.equals("ALL")?"":" AND r.reason=?");
        try(Connection c=connection()){
            int total;try(PreparedStatement s=c.prepareStatement("SELECT COUNT(*) FROM axir_backups b JOIN axir_users u ON b.userId=u.id JOIN axir_reasons r ON b.reasonId=r.id"+filter)){s.setQueryTimeout(5);bind(s,player,category);try(ResultSet r=s.executeQuery()){r.next();total=r.getInt(1);}}
            List<Backup> rows=new ArrayList<>();try(PreparedStatement s=c.prepareStatement(COLUMNS+filter+" ORDER BY b.time DESC,b.id DESC LIMIT 25 OFFSET ?")){s.setQueryTimeout(5);int n=bind(s,player,category);s.setInt(n,page*25);try(ResultSet r=s.executeQuery()){while(r.next())rows.add(row(r));}}
            return new Page(List.copyOf(rows),total,page);
        }
    });}
    private int bind(PreparedStatement s,UUID id,String category)throws SQLException{s.setString(1,id.toString());if(!category.equals("ALL")){s.setString(2,category);return 3;}return 2;}
    CompletableFuture<Backup> findSave(UUID player,String token){return enqueue(()->{
        try(Connection c=connection();PreparedStatement s=c.prepareStatement(COLUMNS+"WHERE u.uuid=? AND b.cause=? ORDER BY b.id DESC LIMIT 1")){s.setQueryTimeout(5);s.setString(1,player.toString());s.setString(2,token);try(ResultSet r=s.executeQuery()){return r.next()?row(r):null;}}
    });}
    CompletableFuture<Loaded> load(UUID expected,int id){return enqueue(()->{
        Backup meta;try(Connection c=connection();PreparedStatement s=c.prepareStatement(COLUMNS+"WHERE b.id=? AND u.uuid=? AND r.reason<>'ENDER_CHEST'")){s.setQueryTimeout(5);s.setInt(1,id);s.setString(2,expected.toString());try(ResultSet r=s.executeQuery()){if(!r.next())throw new IllegalArgumentException("Backup is no longer available");meta=row(r);}}
        try(Connection c=connection();PreparedStatement s=c.prepareStatement("SELECT LENGTH(inventory) FROM axir_storage WHERE id=?")){s.setQueryTimeout(5);s.setInt(1,meta.storageId());try(ResultSet r=s.executeQuery()){if(!r.next()||r.getInt(1)<1||r.getInt(1)>maxBytes)throw new IllegalArgumentException("Backup is missing or exceeds snapshot size limit");}}
        ItemStack[] data=(ItemStack[])getBackup.invoke(database,meta.storageId());if(data==null)throw new IllegalArgumentException("Backup unavailable");
        return new Loaded(meta,data);
    });}
    /** Main thread only; AxIR schedules its own serialization and DB write. A void return is not persistence proof. */
    void requestSave(Player player,ItemStack[] captured,String token)throws Exception{
        if(!available())throw new IllegalStateException("AxIR unavailable");save.invoke(database,captured,player,"MANUAL",token);
    }
    private Backup row(ResultSet r)throws SQLException{return new Backup(r.getInt(1),UUID.fromString(r.getString(2)),r.getString(3),r.getString(4),r.getLong(5),r.getString(6),r.getString(7),r.getInt(8));}
    @Override public void close(){closed=true;}
}
