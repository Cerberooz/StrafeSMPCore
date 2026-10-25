package cerberooz.cerberooz.strafeSMPCore.battle;

import com.google.gson.*;
import org.bukkit.*;
import org.bukkit.block.Biome;
import org.bukkit.entity.Player;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.*;
import org.mockito.*;

import java.io.IOException;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

import static org.mockito.Mockito.*;

/** Real arena lifecycle and durable registry; only Bukkit and FAWE world operations are mocked. */
public final class ArenaMaintenanceVerification {
    private static final String ID = "g128_0_0";
    private static int checks;

    public static void main(String[] args) throws Exception {
        try (var registries = mockStatic(io.papermc.paper.registry.RegistryAccess.class);
             var internals = mockStatic(io.papermc.paper.InternalAPIBridge.class)) {
            var bridge = mock(io.papermc.paper.InternalAPIBridge.class);
            internals.when(io.papermc.paper.InternalAPIBridge::get).thenReturn(bridge);
            var access = mock(io.papermc.paper.registry.RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(access);
            Registry<Biome> biomes = mock(Registry.class);
            doReturn(biomes).when(access).getRegistry(io.papermc.paper.registry.RegistryKey.BIOME);
            captureAndGuardrails();
            failedCapture();
            failedVerification();
            restartEditMode();
            restartInterruptedRecapture();
            checksumValidation();
        }
        System.out.println("Arena maintenance verification passed: " + checks + " checks (mocked world/FAWE boundaries)");
    }

    private static final class Fixture implements AutoCloseable {
        final Path root, registry;
        final JavaPlugin plugin = mock(JavaPlugin.class);
        final World world = mock(World.class);
        final UUID worldId;
        final List<Player> players = new ArrayList<>();
        final Queue<Runnable> callbacks = new ConcurrentLinkedQueue<>();
        final MockedStatic<Bukkit> bukkit;
        final MockedConstruction<FaweCellBackend> backend;
        final ArenaCellService service;
        final AtomicBoolean failCapture = new AtomicBoolean(), failVerify = new AtomicBoolean();
        final AtomicInteger captures = new AtomicInteger(), verifies = new AtomicInteger();
        boolean stopped;

        Fixture(Path existing) throws Exception {
            root = existing == null ? Files.createTempDirectory("strafe-arena-maintenance-") : existing;
            registry = root.resolve("arenas/cells.json");
            worldId = existing == null ? UUID.randomUUID() : UUID.fromString(JsonParser.parseString(Files.readString(registry)).getAsJsonArray().get(0).getAsJsonObject().get("worldId").getAsString());
            if (existing == null) {
                Files.createDirectories(registry.getParent());
                JsonObject c = new JsonObject(); c.addProperty("id",ID); c.addProperty("worldId",worldId.toString());
                c.addProperty("state","DISABLED"); c.addProperty("minX",-64); c.addProperty("minZ",-64); c.addProperty("size",128);
                c.addProperty("templateComplete",true); c.addProperty("biome","plains"); c.addProperty("reason","");
                c.addProperty("rejection",""); c.addProperty("water",0); c.addProperty("samples",576);
                JsonArray cells = new JsonArray(); cells.add(c); Files.writeString(registry,cells.toString());
                Files.createDirectories(legacy(0).getParent()); Files.writeString(legacy(0),"original terrain");
            }
            YamlConfiguration config = new YamlConfiguration();
            config.set("battles.arena-cells.cell-size",128); config.set("battles.arena-cells.world-border-size",128);
            when(plugin.getConfig()).thenReturn(config); when(plugin.getDataFolder()).thenReturn(root.toFile());
            when(plugin.isEnabled()).thenReturn(true); when(plugin.getLogger()).thenReturn(mock(java.util.logging.Logger.class));
            Server server = mock(Server.class); BukkitScheduler scheduler = mock(BukkitScheduler.class);
            Thread owner = Thread.currentThread(); when(server.isPrimaryThread()).thenAnswer(call -> Thread.currentThread() == owner);
            when(plugin.getServer()).thenReturn(server); when(server.getScheduler()).thenReturn(scheduler);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> { callbacks.add(call.getArgument(1)); return mock(BukkitTask.class); });
            when(scheduler.runTaskTimer(eq(plugin),any(Runnable.class),anyLong(),anyLong())).thenReturn(mock(BukkitTask.class));
            when(world.getUID()).thenReturn(worldId); when(world.getPlayers()).thenAnswer(call -> players);
            when(world.getMinHeight()).thenReturn(-64); when(world.getMaxHeight()).thenReturn(320);
            WorldBorder border = mock(WorldBorder.class); when(world.getWorldBorder()).thenReturn(border);
            when(border.getCenter()).thenReturn(new Location(world,0,0,0)); when(border.getSize()).thenReturn(128d);
            Biome biome = mock(Biome.class); when(biome.getKey()).thenReturn(NamespacedKey.minecraft("plains"));
            ChunkSnapshot snapshot = mock(ChunkSnapshot.class); when(snapshot.getBiome(anyInt(),anyInt(),anyInt())).thenReturn(biome);
            when(snapshot.getHighestBlockYAt(anyInt(),anyInt())).thenReturn(70); when(snapshot.getBlockType(anyInt(),anyInt(),anyInt())).thenReturn(Material.STONE);
            Chunk chunk = mock(Chunk.class); when(chunk.getChunkSnapshot(true,true,false)).thenReturn(snapshot);
            when(world.getChunkAtAsync(anyInt(),anyInt(),eq(false))).thenAnswer(call -> CompletableFuture.completedFuture(chunk));
            bukkit = mockStatic(Bukkit.class);
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
            when(Bukkit.getPluginManager().isPluginEnabled("FastAsyncWorldEdit")).thenReturn(true);
            bukkit.when(() -> Bukkit.getWorld("teambattles")).thenReturn(world);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler); bukkit.when(Bukkit::getServer).thenReturn(server);
            bukkit.when(Bukkit::getAverageTickTime).thenReturn(0d); bukkit.when(Bukkit::getTPS).thenReturn(new double[]{20,20,20});
            backend = mockConstruction(FaweCellBackend.class,(mock,context) -> {
                doAnswer(call -> {
                    captures.incrementAndGet(); if(failCapture.get())throw new IOException("capture fixture failure");
                    Path file = call.getArgument(2); Files.createDirectories(file.getParent()); Files.writeString(file,"edited terrain"); return null;
                }).when(mock).capture(anyInt(),anyInt(),any(Path.class));
                doAnswer(call -> {
                    verifies.incrementAndGet(); if(failVerify.get())throw new IOException("verification fixture failure");
                    if(!Files.readString(call.getArgument(2)).equals("edited terrain"))throw new IOException("invalid capture"); return null;
                }).when(mock).verify(anyInt(),anyInt(),any(Path.class));
            });
            service = new ArenaCellService(plugin); service.start();
            waitFor(() -> fieldBool(service,"loaded"));
            flush();
        }
        Path legacy(int i) { return root.resolve("arenas/templates").resolve(worldId.toString()).resolve(ID).resolve(i+".schem"); }
        void pump() { Runnable next; while((next=callbacks.poll())!=null)next.run(); }
        void waitFor(BooleanSupplier ready) throws Exception {
            long until = System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
            while(!ready.getAsBoolean()&&System.nanoTime()<until){pump();Thread.sleep(2);}
            pump(); if(!ready.getAsBoolean())throw new AssertionError("async fixture timeout; state="+service.cells());
        }
        void flush() throws Exception {
            ExecutorService journal = (ExecutorService)get(service,"journal"); journal.submit(() -> {}).get(5,TimeUnit.SECONDS); pump();
        }
        void await(CompletableFuture<Boolean> result) throws Exception { waitFor(result::isDone); if(!result.join())throw new AssertionError("missing cell"); }
        String state() { return service.cells().getFirst().state(); }
        Object cell() { return ((Map<?,?>)get(service,"registry")).get(ID); }
        void tick() throws Exception { pump(); invoke(service,"tick"); pump(); }
        void completeCapture() throws Exception {
            long until = System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
            while(state().equals("RECAPTURING")&&System.nanoTime()<until){tick();Thread.sleep(2);}
            waitFor(() -> !fieldBool(cell(),"busy")); flush();
            check(!state().equals("RECAPTURING"),"capture completes within fixture deadline");
        }
        Player player(boolean admin) {
            Player player=mock(Player.class); when(player.hasPermission("strafesmpcore.admin")).thenReturn(admin);
            when(player.getLocation()).thenReturn(new Location(world,0,70,0)); players.add(player); return player;
        }
        void stop() throws Exception {
            if(stopped)return; stopped=true; service.close();
            ((ExecutorService)get(service,"workers")).awaitTermination(5,TimeUnit.SECONDS);
            ((ExecutorService)get(service,"journal")).awaitTermination(5,TimeUnit.SECONDS); pump();
            backend.close(); bukkit.close();
        }
        public void close() throws Exception { stop(); }
    }

    private static void captureAndGuardrails() throws Exception {
        try(Fixture f=new Fixture(null)) {
            Player visitor=f.player(false); rejected(f.service.beginEdit(ID),"non-admin occupant blocks editing"); f.players.remove(visitor);
            set(f.cell(),"state","IN_USE"); rejected(f.service.beginEdit(ID),"active cell cannot be edited"); set(f.cell(),"state","DISABLED");
            f.await(f.service.beginEdit(ID)); check(f.state().equals("EDITING"),"edit mode enters durably");
            check(f.service.reserveReady().join()==null,"editing cell cannot be reserved");
            rejected(f.service.enable(ID),"enable cannot bypass maintenance"); rejected(f.service.beginEdit(ID),"duplicate edit request refused");
            Player admin=f.player(true);
            Method blocked=ArenaCellService.class.getDeclaredMethod("blockedFor",Player.class,Location.class); blocked.setAccessible(true);
            check(!(boolean)blocked.invoke(f.service,admin,new Location(f.world,0,70,0)),"admin can build in edit mode");
            check((boolean)blocked.invoke(f.service,visitor,new Location(f.world,0,70,0)),"normal players cannot build in edit mode");
            rejected(f.service.recapture(ID),"occupied edited cell cannot be captured");
            rejected(f.service.discardEdits(ID),"occupied edited cell cannot be discarded");
            f.players.clear(); f.await(f.service.recapture(ID));
            check(f.service.resetting(new Location(f.world,0,70,0)),"recapture blocks new visits");
            rejected(f.service.recapture(ID),"duplicate capture refused");
            f.tick(); f.waitFor(() -> (int)get(f.cell(),"cursor")>0);
            check(get(f.cell(),"templateRevision")==null,"partial capture never activates new template");
            f.completeCapture();
            check(f.state().equals("READY"),"verified capture becomes ready");
            check(f.captures.get()==64&&f.verifies.get()==64,"each of 64 chunks captured and verified");
            String revision=(String)get(f.cell(),"templateRevision"); check(revision!=null,"new template revision selected");
            JsonObject saved=JsonParser.parseString(Files.readString(f.registry)).getAsJsonArray().get(0).getAsJsonObject();
            check(saved.get("templateRevision").getAsString().equals(revision),"active revision is durably journaled");
            check(Files.readString(f.legacy(0)).equals("original terrain"),"original template remains untouched");
            check(Files.readString(f.legacy(0).getParent().resolve("versions").resolve(revision).resolve("63.schem")).equals("edited terrain"),"version contains final chunk");
            check(f.service.readyCount()==1,"captured arena is eligible for matchmaking");
        }
    }
    private static void failedCapture() throws Exception {
        try(Fixture f=new Fixture(null)) {
            f.await(f.service.beginEdit(ID)); f.failCapture.set(true); f.await(f.service.recapture(ID)); f.completeCapture();
            check(f.state().equals("EDITING")&&get(f.cell(),"templateRevision")==null,"capture failure returns to editing with original active");
            check(f.service.readyCount()==0,"failed recapture never enters matchmaking");
            f.await(f.service.discardEdits(ID)); check(f.state().equals("RESETTING"),"discard queues old-template restoration");
            check(get(f.cell(),"biome").equals("plains")&&(int)get(f.cell(),"samples")==576,"discard restores old validation metadata");
            check(Files.readString(f.legacy(0)).equals("original terrain"),"failed recapture did not overwrite original");
        }
    }
    private static void failedVerification() throws Exception {
        try(Fixture f=new Fixture(null)) {
            f.await(f.service.beginEdit(ID)); f.failVerify.set(true); f.await(f.service.recapture(ID)); f.completeCapture();
            check(f.state().equals("EDITING")&&get(f.cell(),"templateRevision")==null,"verification failure retains old active template");
            check(f.service.readyCount()==0,"verification failure leaves arena unavailable");
        }
    }
    private static void restartEditMode() throws Exception {
        Path root;
        try(Fixture f=new Fixture(null)){f.await(f.service.beginEdit(ID));root=f.root;}
        try(Fixture f=new Fixture(root)) {
            check(f.state().equals("EDITING"),"restart preserves edit mode");
            verify(f.backend.constructed().getFirst(),never()).restore(anyInt(),anyInt(),any());
            check(f.service.reserveReady().join()==null,"restart cannot allocate an edited arena");
        }
    }
    private static void restartInterruptedRecapture() throws Exception {
        Path root;
        try(Fixture f=new Fixture(null)) {
            f.await(f.service.beginEdit(ID));f.await(f.service.recapture(ID));f.tick();
            f.waitFor(() -> (int)get(f.cell(),"cursor")>0); root=f.root;
        }
        try(Fixture f=new Fixture(root)) {
            check(f.state().equals("EDITING")&&get(f.cell(),"pendingRevision")==null,"interrupted recapture restarts in edit mode");
            check(get(f.cell(),"templateRevision")==null,"interrupted version was never promoted");
            check(Files.readString(f.legacy(0)).equals("original terrain"),"old template survives interrupted capture");
            verify(f.backend.constructed().getFirst(),never()).restore(anyInt(),anyInt(),any());
        }
    }
    private static void checksumValidation() throws Exception {
        FaweCellBackend backend=mock(FaweCellBackend.class,CALLS_REAL_METHODS);set(backend,"minY",-64);set(backend,"maxY",319);
        Path file=Files.createTempFile("arena-checksum-",".schem");Files.writeString(file,"captured chunk");
        String hash=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        Files.writeString(file.resolveSibling(file.getFileName()+".meta"),"cx=0\ncz=0\nminY=-64\nmaxY=319\nsha256="+hash+"\n");
        backend.verify(0,0,file);check(true,"valid identity/checksum passes");
        try{backend.verify(1,0,file);throw new AssertionError("coordinate mismatch accepted");}catch(IOException expected){check(true,"wrong chunk identity rejected");}
        Files.writeString(file,"corrupted");
        try{backend.verify(0,0,file);throw new AssertionError("corruption accepted");}catch(IOException expected){check(true,"checksum corruption rejected");}
    }
    private static void rejected(CompletableFuture<Boolean> future,String label) {
        try{future.join();throw new AssertionError(label);}catch(CompletionException expected){check(true,label);}
    }
    private static Object get(Object target,String name) {try{Field f=target.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(target);}catch(Exception e){throw new AssertionError(e);}}
    private static boolean fieldBool(Object target,String name){return (boolean)get(target,name);}
    private static void set(Object target,String name,Object value)throws Exception{Field f=target.getClass().getDeclaredField(name);f.setAccessible(true);f.set(target,value);}
    private static void invoke(Object target,String name)throws Exception{Method m=target.getClass().getDeclaredMethod(name);m.setAccessible(true);m.invoke(target);}
    private static void check(boolean ok,String label){checks++;if(!ok)throw new AssertionError(label);}
}


