package cerberooz.cerberooz.strafeSMPCore.media;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/** Focused standalone SQLite regression checks; never connects to a live server. */
public final class MediaStoreVerification {
    private static int checks;
    static <T>T await(CompletableFuture<T> f)throws Exception{return f.get(10,TimeUnit.SECONDS);}
    static void check(boolean condition,String label){if(!condition)throw new AssertionError(label);checks++;}
    static MediaStore.Row create(MediaStore store,UUID owner,String canonical,List<String> commands)throws Exception{
        return await(store.create(owner,"Demo","Example","youtube","https://youtube.com/watch?v=abcdefghijk",canonical,commands,List.of("Coins"),5));
    }
    static void failure(CompletableFuture<?> f)throws Exception{try{await(f);throw new AssertionError("Expected rejection");}catch(ExecutionException expected){checks++;}}
    private static void verifyLegacy(Path folder)throws Exception{
        Path legacy=folder.resolve("legacy.db"),targetFile=folder.resolve("imported.db");String node=UUID.randomUUID().toString(),id=UUID.randomUUID().toString();
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+legacy);Statement statement=c.createStatement()){
            statement.execute("CREATE TABLE submissions(id TEXT PRIMARY KEY,owner TEXT,name TEXT,title TEXT,platform TEXT,link TEXT,canonical TEXT,submitted BIGINT,status TEXT,commands TEXT,rewards TEXT,`cursor` INTEGER,running INTEGER,channel TEXT,message TEXT,reviewer TEXT)");
            statement.execute("PRAGMA user_version=1");
            try(PreparedStatement p=c.prepareStatement("INSERT INTO submissions VALUES(?,?,'Demo','Legacy','youtube','https://youtube.com/watch?v=abcdefghijk','legacy-video',123,'CLAIMING','[\"once\"]','[\"Coins\"]',0,1,'','','')")){p.setString(1,id);p.setString(2,UUID.randomUUID().toString());p.executeUpdate();}
        }
        try(Connection target=DriverManager.getConnection("jdbc:sqlite:"+targetFile);Statement statement=target.createStatement()){
            MediaSchema.initialize(target,false,legacy,node);
            try(ResultSet r=statement.executeQuery("SELECT status,running FROM media_submissions")){check(r.next()&&r.getString(1).equals("REVIEW")&&r.getInt(2)==0,"legacy uncertain reward imported safely");}
            MediaSchema.initialize(target,false,legacy,node);
            try(ResultSet r=statement.executeQuery("SELECT count(*) FROM media_submissions")){check(r.next()&&r.getInt(1)==1,"legacy import is idempotent");}
            try{MediaSchema.importLegacy(target,Files.copy(legacy,folder.resolve("conflicting-legacy.db")),UUID.randomUUID().toString());throw new AssertionError("Conflicting import accepted");}catch(SQLException expected){checks++;}
            try(ResultSet r=statement.executeQuery("SELECT count(*) FROM media_imports")){check(r.next()&&r.getInt(1)==1,"conflict rolls back import marker");}
        }
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+legacy);Statement statement=c.createStatement();ResultSet r=statement.executeQuery("SELECT status,running FROM submissions")){check(r.next()&&r.getString(1).equals("CLAIMING")&&r.getInt(2)==1,"legacy source remains unchanged");}
        check(Files.exists(legacy),"legacy backup file retained");
        check(Files.exists(legacy.resolveSibling("legacy.db.imported")),"import receipt retained");
        try(Connection target=DriverManager.getConnection("jdbc:sqlite:"+folder.resolve("new-target.db"))){
            try{MediaSchema.initialize(target,false,legacy,node);throw new AssertionError("Stale backup reimported into new target");}catch(SQLException expected){checks++;}
        }
    }

    public static void main(String[] args)throws Exception{
        Path folder=Files.createTempDirectory("strafe-media-checks"),file=folder.resolve("media.db");
        UUID owner=UUID.randomUUID(),other=UUID.randomUUID();MediaStore store=new MediaStore(file);
        try{
            check(MediaLinks.canonical("https://youtube.com/watch?v=abcdefghijk&t=30").equals(MediaLinks.canonical("https://youtu.be/abcdefghijk")),"YouTube aliases deduplicate");
            check(MediaLinks.canonical("https://youtube.com/shorts/abcdefghijk").equals("youtube:abcdefghijk"),"YouTube shorts canonicalized");
            check(MediaLinks.canonical("https://www.tiktok.com/@one/video/123").equals("tiktok:123"),"TikTok video canonicalized");
            check(!MediaLinks.canonical("https://not-tiktok.com/@one/video/123").equals("tiktok:123"),"lookalike TikTok domain does not collide");
            check(!MediaLinks.canonical("https://tiktok.com.evil.example/@one/video/123").equals("tiktok:123"),"TikTok suffix attack does not collide");
            try{MediaLinks.validate("https://user:pass@youtube.com/watch?v=abcdefghijk");throw new AssertionError("credentials accepted");}catch(java.net.URISyntaxException expected){checks++;}
            try{MediaLinks.validate("http://youtube.com/watch?v=abcdefghijk");throw new AssertionError("HTTP accepted");}catch(java.net.URISyntaxException expected){checks++;}
            await(store.start());var row=create(store,owner,"one",List.of("first %player%","second %player%"));
            failure(store.create(other,"Other","Duplicate","youtube",row.link(),"one",List.of(),List.of(),5));
            check(await(store.page(owner.toString(),0)).size()==1,"owner sees own row");
            check(await(store.page(other.toString(),0)).isEmpty(),"other player cannot list it");
            check(!await(store.decide(row.id(),"WITHDRAWN","other",other.toString())),"withdraw owner enforced");
            check(await(store.next(row.id(),owner.toString()))==null,"pending cannot claim");
            var first=store.decide(row.id(),"APPROVED","reviewer",null);var second=store.decide(row.id(),"DENIED","reviewer",null);
            check(await(first)&&!await(second),"first reviewer wins");
            check(await(store.next(row.id(),other.toString()))==null,"reward owner enforced");
            var lease=await(store.next(row.id(),owner.toString()));check(lease!=null,"reward reserved");
            check(await(store.next(row.id(),owner.toString()))==null,"duplicate lease blocked");
            await(store.defer(lease));lease=await(store.next(row.id(),owner.toString()));
            check(await(store.dispatchIntent(lease)),"durable dispatch intent");
            check(!await(store.dispatchIntent(lease)),"intent cannot be repeated");
            await(store.finish(lease,true));check(await(store.get(row.id())).cursor()==1,"successful cursor saved");
            var finalStep=await(store.next(row.id(),owner.toString()));check(finalStep.command().equals("second %player%"),"only next command returned");
            await(store.dispatchIntent(finalStep));await(store.finish(finalStep,false));check(await(store.get(row.id())).status().equals("REVIEW"),"uncertain command quarantined");
            check(await(store.next(row.id(),owner.toString()))==null,"review is not replayed");
            check(await(store.resolve(row.id(),false)),"acknowledge delivered step");check(!await(store.resolve(row.id(),true)),"resolution applies once");
            await(store.next(row.id(),owner.toString()));check(await(store.get(row.id())).status().equals("CLAIMED"),"all steps claimed");
            check(await(store.next(row.id(),owner.toString()))==null,"claimed cannot replay");
            var reserved=create(store,owner,"reserved",List.of("safe"));await(store.decide(reserved.id(),"APPROVED","reviewer",null));await(store.next(reserved.id(),owner.toString()));
            var dispatched=create(store,owner,"dispatched",List.of("uncertain"));await(store.decide(dispatched.id(),"APPROVED","reviewer",null));await(store.dispatchIntent(await(store.next(dispatched.id(),owner.toString()))));
            var queued=create(store,owner,"discord",List.of());check(await(store.discordPending()).stream().anyMatch(r->r.id().equals(queued.id())),"pending enters Discord outbox");
            await(store.discordFailed(queued.id()));check(await(store.discordPending()).stream().noneMatch(r->r.id().equals(queued.id())),"backoff skips failing request");
            await(store.message(queued.id(),"123456789012345678","234567890123456789"));await(store.decide(queued.id(),"DENIED","reviewer",null));
            check(await(store.discordPending()).stream().anyMatch(r->r.id().equals(queued.id())),"changed status enters outbox");
            await(store.discordSynced(queued.id(),"DENIED"));check(await(store.discordPending()).stream().noneMatch(r->r.id().equals(queued.id())),"ack clears dirty status");
            store.close();store=new MediaStore(file);await(store.start());
            check(await(store.get(dispatched.id())).status().equals("REVIEW"),"crashed dispatch quarantined");
            check(await(store.get(reserved.id())).status().equals("CLAIMING"),"unexecuted reservation can resume");
            check(await(store.next(reserved.id(),owner.toString()))!=null,"reservation released after restart");
            try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+file);Statement s=c.createStatement()){
                try(ResultSet r=s.executeQuery("EXPLAIN QUERY PLAN SELECT * FROM media_submissions ORDER BY submitted DESC,id LIMIT 46 OFFSET 0")){
                    boolean indexed=false;while(r.next())indexed|=r.getString(4).contains("media_all_time");check(indexed,"global page uses index");
                }
                try(ResultSet r=s.executeQuery("EXPLAIN QUERY PLAN SELECT * FROM media_submissions WHERE ((message='' AND status='PENDING') OR (message<>'' AND discord_status<>status)) AND discord_retry_at<=9999999999999 ORDER BY discord_retry_at,submitted LIMIT 20")){
                    boolean indexed=false;while(r.next())indexed|=r.getString(4).contains("media_discord_due");check(indexed,"outbox uses partial index");
                }
            }
            var closing=create(store,other,"closing",List.of("never dispatched"));await(store.decide(closing.id(),"APPROVED","reviewer",null));var closingLease=await(store.next(closing.id(),other.toString()));await(store.dispatchIntent(closingLease));await(store.defer(closingLease));
            check(await(store.next(closing.id(),other.toString()))!=null,"deferred preparation is claimable again");
            var shared=create(store,other,"shared",List.of("once"));await(store.decide(shared.id(),"APPROVED","reviewer",null));var owned=await(store.next(shared.id(),other.toString()));
            MediaStore another=new MediaStore(file,UUID.randomUUID().toString());
            try{await(another.start());check(await(another.next(shared.id(),other.toString()))==null,"other backend startup cannot release live reservation");check(!await(another.dispatchIntent(owned)),"other node cannot prepare owned reward");await(another.defer(owned));check(await(store.dispatchIntent(owned)),"other node cannot defer owned reward");await(another.finish(owned,true));check(await(store.get(shared.id())).cursor()==0,"other node cannot acknowledge reward");await(store.finish(owned,true));check(await(store.get(shared.id())).status().equals("CLAIMED"),"owning node completes reward");
                check(await(store.claimDiscord(shared.id())),"Discord lease acquired");check(!await(another.claimDiscord(shared.id())),"other node cannot duplicate Discord request");await(another.discordSynced(shared.id(),"CLAIMED"));check(!await(another.claimDiscord(shared.id())),"other node cannot release Discord lease");await(store.discordSynced(shared.id(),"CLAIMED"));check(await(another.claimDiscord(shared.id())),"Discord lease released by owner");
            }finally{another.close();}
            verifyLegacy(folder);
            System.out.println("Media persistence checks passed: "+checks);
        }finally{store.close();}
    }
}
