package cerberooz.cerberooz.strafeSMPCore.axir;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/** Single-owner SQLite journal. No JDBC operation runs on a server/JDA callback thread. */
final class AxirStore implements AutoCloseable {
    private static final Map<Path,CompletableFuture<Void>> OWNERS=new HashMap<>();
    private final CompletableFuture<Void> terminated=new CompletableFuture<>();
    private static final String LIGHT="SELECT id,player,name,backup,mode,actor,channel,NULL AS payload,state,detail,created FROM jobs";
    record Job(String id,UUID player,String name,int backup,String mode,String actor,String channel,byte[] payload,String state,String detail,long created) { }
    record Notice(long id,String actor,String channel,String text) { }
    record Proof(int count,String latest) { }
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(128),r->{Thread t=new Thread(r,"Strafe-AXIR-journal");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy()){
        @Override protected void terminated(){try{if(db!=null)db.close();}catch(SQLException ignored){}finally{terminated.complete(null);}}
    };
    private Connection db;
    private final Path file;
    private final CompletableFuture<Void> ready;
    AxirStore(Path file){
        this.file=file.toAbsolutePath();
        CompletableFuture<Void> previous;synchronized(OWNERS){previous=OWNERS.put(file.toAbsolutePath().normalize(),terminated);}
        ready=(previous==null?CompletableFuture.<Void>completedFuture(null):previous).thenCompose(ignored->submit(()->{
        Files.createDirectories(file.toAbsolutePath().getParent());db=DriverManager.getConnection("jdbc:sqlite:"+file.toAbsolutePath());
        try(Statement s=db.createStatement()){
            s.execute("PRAGMA journal_mode=WAL");s.execute("PRAGMA synchronous=FULL");s.execute("PRAGMA busy_timeout=3000");
            s.execute("CREATE TABLE IF NOT EXISTS jobs(id TEXT PRIMARY KEY,player TEXT NOT NULL,name TEXT NOT NULL,backup INTEGER NOT NULL,mode TEXT NOT NULL,actor TEXT NOT NULL,channel TEXT NOT NULL,payload BLOB NOT NULL,state TEXT NOT NULL,detail TEXT NOT NULL DEFAULT '',created INTEGER NOT NULL,updated INTEGER NOT NULL DEFAULT 0,before_items BLOB,after_items BLOB)");
            Set<String> jobColumns=new HashSet<>();try(ResultSet r=s.executeQuery("PRAGMA table_info(jobs)")){while(r.next())jobColumns.add(r.getString("name"));}
            if(!jobColumns.contains("updated"))s.execute("ALTER TABLE jobs ADD COLUMN updated INTEGER NOT NULL DEFAULT 0");
            s.execute("CREATE INDEX IF NOT EXISTS axir_jobs_updated ON jobs(updated)");
            s.execute("CREATE INDEX IF NOT EXISTS axir_jobs_receipts ON jobs(player,updated DESC)");
            s.execute("CREATE INDEX IF NOT EXISTS axir_jobs_proof ON jobs(player,backup,state,updated DESC)");
            s.execute("CREATE INDEX IF NOT EXISTS axir_jobs_player ON jobs(player,created)");
            s.execute("CREATE INDEX IF NOT EXISTS axir_jobs_state ON jobs(state,created)");
            s.execute("CREATE TABLE IF NOT EXISTS notices(id INTEGER PRIMARY KEY AUTOINCREMENT,actor TEXT NOT NULL,channel TEXT NOT NULL,text TEXT NOT NULL,sent INTEGER NOT NULL DEFAULT 0,attempts INTEGER NOT NULL DEFAULT 0,next_attempt INTEGER NOT NULL DEFAULT 0)");
            Set<String> columns=new HashSet<>();try(ResultSet r=s.executeQuery("PRAGMA table_info(notices)")){while(r.next())columns.add(r.getString("name"));}
            if(!columns.contains("attempts"))s.execute("ALTER TABLE notices ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0");
            if(!columns.contains("next_attempt"))s.execute("ALTER TABLE notices ADD COLUMN next_attempt INTEGER NOT NULL DEFAULT 0");
            s.execute("CREATE INDEX IF NOT EXISTS axir_notices_pending ON notices(sent,next_attempt,id)");
        }
        // An interrupted main-thread apply may or may not have reached playerdata. Never automatically replay it.
        List<Job> interrupted=query(LIGHT+" WHERE state='APPLYING'");
        for(Job job:interrupted)transition(job.id(),"REVIEW","Interrupted delivery; inspect inventory and safety copy before resolving.");
        return null;
    }));}
    CompletableFuture<Void> ready(){return ready;}
    private <T> CompletableFuture<T> submit(Work<T> action){CompletableFuture<T> future=new CompletableFuture<>();try{worker.execute(()->{try{future.complete(action.run());}catch(Exception e){future.completeExceptionally(e);}});}catch(RejectedExecutionException e){future.completeExceptionally(e);}return future;}
    private <T> CompletableFuture<T> run(Work<T> action){return ready.thenCompose(v->submit(action));}
    @FunctionalInterface private interface Work<T>{T run()throws Exception;}
    CompletableFuture<Integer> completed(UUID player,int backup){return run(()->count("SELECT COUNT(*) FROM jobs WHERE player=? AND backup=? AND state='DONE'",player.toString(),backup));}
    CompletableFuture<Proof> proof(UUID player,int backup){return run(()->proofNow(player,backup));}
    private Proof proofNow(UUID player,int backup)throws SQLException{int count=count("SELECT COUNT(*) FROM jobs WHERE player=? AND backup=? AND state='DONE'",player.toString(),backup);List<Job> rows=query(LIGHT+" WHERE player=? AND backup=? AND state='DONE' ORDER BY updated DESC,id DESC LIMIT 1",player.toString(),backup);return new Proof(count,rows.isEmpty()?"":rows.getFirst().id());}
    CompletableFuture<Job> create(String id,UUID player,String name,int backup,String mode,String actor,String channel,byte[] payload,int repeats,String previous,int maxPending,int perPlayer){byte[] frozen=payload.clone();return run(()->{
        requireSpace(frozen.length*3L);
        db.setAutoCommit(false);try{
            Job existing=one(id);if(existing!=null){db.commit();return existing;}
            if(count("SELECT COUNT(*) FROM jobs WHERE state NOT IN ('DONE','CANCELLED')")>=maxPending||count("SELECT COUNT(*) FROM jobs WHERE player=? AND state NOT IN ('DONE','CANCELLED')",player.toString())>=perPlayer)throw new IllegalStateException("Pending refund limit reached");
            if(count("SELECT COUNT(*) FROM jobs WHERE player=? AND backup=? AND state NOT IN ('DONE','CANCELLED')",player.toString(),backup)>0)throw new IllegalStateException("This backup already has an unresolved refund");
            if(!proofNow(player,backup).equals(new Proof(repeats,previous)))throw new IllegalStateException("Refund history changed; review again");
            try(PreparedStatement s=db.prepareStatement("INSERT INTO jobs(id,player,name,backup,mode,actor,channel,payload,state,created) VALUES(?,?,?,?,?,?,?,?,'QUEUED',?)")){bind(s,id,player.toString(),name,backup,mode,actor,channel,frozen,System.currentTimeMillis());s.executeUpdate();}
            db.commit();return one(id);
        }catch(Exception e){db.rollback();throw e;}finally{db.setAutoCommit(true);}
    });}
    CompletableFuture<List<Job>> pending(){return pending(128);}
    CompletableFuture<List<Job>> pending(int limit){return run(()->query(LIGHT+" WHERE state IN ('QUEUED','WAITING') ORDER BY created LIMIT ?",Math.clamp(limit,1,1000)));}
    CompletableFuture<List<Job>> history(UUID player){return run(()->query(LIGHT+" WHERE player=? ORDER BY created DESC LIMIT 25",player.toString()));}
    CompletableFuture<Job> get(String id){return run(()->one(id));}
    CompletableFuture<byte[]> safety(String id,UUID player){return run(()->{try(PreparedStatement s=db.prepareStatement("SELECT before_items FROM jobs WHERE id=? AND player=?")){bind(s,id,player.toString());try(ResultSet r=s.executeQuery()){return r.next()?r.getBytes(1):null;}}});}
    CompletableFuture<Job> latestCompleted(UUID player){return run(()->{List<Job> rows=query(LIGHT+" WHERE player=? AND (state='DONE' OR after_items IS NOT NULL AND state='REVIEW') ORDER BY updated DESC,id DESC LIMIT 1",player.toString());return rows.isEmpty()?null:rows.getFirst();});}
    CompletableFuture<Boolean> prepare(String id,byte[] before,byte[] after){byte[] a=before.clone(),b=after.clone();return run(()->{
        requireSpace((long)a.length+b.length);
        try(PreparedStatement s=db.prepareStatement("UPDATE jobs SET state='APPLYING',detail='',before_items=?,after_items=?,updated=(SELECT COALESCE(MAX(updated),0)+1 FROM jobs) WHERE id=? AND state IN ('QUEUED','WAITING')")){bind(s,a,b,id);return s.executeUpdate()==1;}
    });}
    private void requireSpace(long extra)throws Exception{if(Files.getFileStore(file).getUsableSpace()<64L*1024*1024+extra)throw new IllegalStateException("AXIR journal requires at least 64 MiB free disk space");}
    CompletableFuture<Void> archive(int days){return run(()->{
        try(PreparedStatement s=db.prepareStatement("UPDATE jobs SET payload=X'',before_items=NULL,after_items=CASE WHEN after_items IS NULL THEN NULL ELSE X'' END WHERE state IN ('DONE','CANCELLED') AND created<? AND (LENGTH(payload)>0 OR before_items IS NOT NULL OR LENGTH(after_items)>0)")){s.setLong(1,System.currentTimeMillis()-TimeUnit.DAYS.toMillis(Math.max(1,days)));s.executeUpdate();}
        try(Statement s=db.createStatement()){s.executeUpdate("DELETE FROM notices WHERE sent<>0 AND id < (SELECT COALESCE(MAX(id),0)-1000 FROM notices)");}
        return null;
    });}
    CompletableFuture<Void> state(String id,String state,String detail){return run(()->{transition(id,state,detail);return null;});}
    CompletableFuture<Void> abort(String id,String detail){return run(()->{transition(id,"WAITING",detail,Set.of("APPLYING"));return null;});}
    CompletableFuture<Boolean> resolve(String id,String action){return run(()->{
        Job job=one(id);if(job==null)return false;
        String next=switch(action){case "cancel"->"CANCELLED";case "delivered"->"DONE";case "retry"->"QUEUED";default->throw new IllegalArgumentException("Invalid resolution");};
        if(job.state().equals("DONE")||job.state().equals("CANCELLED")||job.state().equals("APPLYING"))return false;
        // REVIEW cannot be retried; an operator must first establish whether it was delivered.
        if(action.equals("retry")&&!Set.of("QUEUED","WAITING").contains(job.state()))return false;
        if(action.equals("delivered")&&!job.state().equals("REVIEW"))return false;
        transition(id,next,action.equals("cancel")&&job.state().equals("REVIEW")?"Staff confirmed not delivered":"Resolved by staff",Set.of(job.state()));return true;
    });}
    private void transition(String id,String state,String detail)throws SQLException{
        Set<String> expected=switch(state){case "WAITING"->Set.of("QUEUED","WAITING");case "DONE"->Set.of("APPLYING");case "REVIEW"->Set.of("QUEUED","WAITING","APPLYING","DONE");default->throw new IllegalArgumentException("Unsupported transition");};
        transition(id,state,detail,expected);
    }
    private void transition(String id,String state,String detail,Set<String> expected)throws SQLException{
        db.setAutoCommit(false);try{List<Job> rows=query(LIGHT+" WHERE id=?",id);Job job=rows.isEmpty()?null:rows.getFirst();if(job!=null){boolean notify=!job.state().equals(state)||!job.detail().equals(detail);
            if(!expected.contains(job.state())){db.commit();return;}
            try(PreparedStatement s=db.prepareStatement("UPDATE jobs SET state=?,detail=?,updated=(SELECT COALESCE(MAX(updated),0)+1 FROM jobs) WHERE id=?")){bind(s,state,detail,id);s.executeUpdate();}
            if(notify)try(PreparedStatement s=db.prepareStatement("INSERT INTO notices(actor,channel,text) VALUES(?,?,?)")){bind(s,job.actor(),job.channel(),"Refund `"+id.substring(0,8)+"` for **"+job.name()+"** — "+state.toLowerCase(Locale.ROOT)+". "+detail);s.executeUpdate();}
        }db.commit();}catch(SQLException e){db.rollback();throw e;}finally{db.setAutoCommit(true);}
    }
    CompletableFuture<List<Notice>> notices(){return run(()->{List<Notice> rows=new ArrayList<>();try(PreparedStatement s=db.prepareStatement("SELECT * FROM notices WHERE sent=0 AND next_attempt<=? ORDER BY next_attempt,id LIMIT 10")){s.setLong(1,System.currentTimeMillis());try(ResultSet r=s.executeQuery()){while(r.next())rows.add(new Notice(r.getLong("id"),r.getString("actor"),r.getString("channel"),r.getString("text")));}}return rows;});}
    CompletableFuture<Void> failedNotice(long id){return run(()->{try(PreparedStatement s=db.prepareStatement("UPDATE notices SET attempts=attempts+1,next_attempt=?,sent=CASE WHEN attempts>=9 THEN -1 ELSE 0 END WHERE id=?")){s.setLong(1,System.currentTimeMillis()+60000);s.setLong(2,id);s.executeUpdate();}return null;});}
    CompletableFuture<Void> sent(long id){return run(()->{try(PreparedStatement s=db.prepareStatement("UPDATE notices SET sent=1 WHERE id=?")){s.setLong(1,id);s.executeUpdate();}try(Statement s=db.createStatement()){s.executeUpdate("DELETE FROM notices WHERE sent=1 AND id < (SELECT COALESCE(MAX(id),0)-1000 FROM notices)");}return null;});}
    private int count(String sql,Object... values)throws SQLException{try(PreparedStatement s=db.prepareStatement(sql)){bind(s,values);try(ResultSet r=s.executeQuery()){return r.next()?r.getInt(1):0;}}}
    private Job one(String id)throws SQLException{List<Job> rows=query("SELECT * FROM jobs WHERE id=?",id);return rows.isEmpty()?null:rows.getFirst();}
    private List<Job> query(String sql,Object... values)throws SQLException{List<Job> rows=new ArrayList<>();try(PreparedStatement s=db.prepareStatement(sql)){bind(s,values);try(ResultSet r=s.executeQuery()){while(r.next())rows.add(new Job(r.getString("id"),UUID.fromString(r.getString("player")),r.getString("name"),r.getInt("backup"),r.getString("mode"),r.getString("actor"),r.getString("channel"),r.getBytes("payload"),r.getString("state"),r.getString("detail"),r.getLong("created")));}}return List.copyOf(rows);}
    private static void bind(PreparedStatement s,Object... values)throws SQLException{for(int i=0;i<values.length;i++)s.setObject(i+1,values[i]);}
    @Override public void close(){worker.shutdown();}
}
