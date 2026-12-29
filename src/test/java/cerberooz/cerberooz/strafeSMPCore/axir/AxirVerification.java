package cerberooz.cerberooz.strafeSMPCore.axir;

import org.bukkit.*;
import org.bukkit.block.ShulkerBox;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.*;
import org.bukkit.persistence.PersistentDataContainer;
import java.lang.reflect.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.mockito.Mockito.*;

/** Real SQLite and Java2D; Bukkit item boundaries are mocked. No Discord credentials/server required. */
public final class AxirVerification {
    private static int checks;
    private static final Map<ItemStack,String> identities=new IdentityHashMap<>();
    public static void main(String[] args)throws Exception{
        storage();configuration();bridgeLookup();
        try(var registries=mockStatic(io.papermc.paper.registry.RegistryAccess.class)){
            registries.when(io.papermc.paper.registry.RegistryAccess::registryAccess).thenReturn(mock(io.papermc.paper.registry.RegistryAccess.class,RETURNS_DEEP_STUBS));
            Registry<org.bukkit.block.BlockType> blocks=Registry.BLOCK;
            doReturn(null).when(blocks).getOrThrow(any(net.kyori.adventure.key.Key.class));
            doAnswer(c->mock(org.bukkit.block.BlockType.class)).when(blocks).get(any(NamespacedKey.class));
            doReturn(null).when(Registry.MENU).getOrThrow(any(net.kyori.adventure.key.Key.class));
            items();ui();delivery();
        }
        images();
        System.out.println("AXIR verification passed: "+checks+" assertions (real SQLite/Java2D; mocked Bukkit/Discord boundaries)");
    }
    private static void storage()throws Exception{
        Path file=Files.createTempDirectory("strafe-axir-").resolve("refunds.db");UUID player=UUID.randomUUID();AxirStore store=new AxirStore(file);await(store.ready());
        byte[] frozen={1,2,3};String first=id();var create=store.create(first,player,"Tester",10,"replace","123456789012345678","223456789012345678",frozen,0,"",128,5);frozen[0]=9;
        check(await(create).payload()[0]==1,"payload frozen before worker sees it");
        check(await(store.create(first,player,"Tester",10,"replace","a","b",new byte[]{7},0,"",128,5)).id().equals(first),"same confirmation is idempotent");
        check(await(store.pending()).getFirst().payload()==null,"polling does not load payload blobs");
        fail(store.create(id(),player,"Tester",10,"replace","a","b",new byte[]{1},0,"",128,5),"same pending backup cannot repeat");
        check(await(store.prepare(first,new byte[]{4},new byte[]{5})),"durable before/after claim");
        check(!await(store.prepare(first,new byte[]{6},new byte[]{7})),"duplicate apply claim rejected");
        check(Arrays.equals(await(store.safety(first,player)),new byte[]{4}),"safety copy accessible");
        check(await(store.safety(first,UUID.randomUUID()))==null,"safety copy UUID scoped");
        check(!await(store.resolve(first,"cancel")),"cannot cancel in-flight apply");
        await(store.state(first,"DONE","Delivered."));
        await(store.state(first,"WAITING","Stale offline state"));await(store.abort(first,"Stale callback"));
        check(await(store.get(first)).state().equals("DONE"),"stale wait/abort cannot resurrect DONE");
        check(!await(store.resolve(first,"retry")),"DONE cannot replay");
        var proof=await(store.proof(player,10));check(proof.count()==1&&proof.latest().equals(first),"repeat confirmation tied to previous operation");
        fail(store.create(id(),player,"Tester",10,"replace","a","b",new byte[]{1},1,"wrong",128,5),"changed repeat operation rejected");
        String repeat=id();await(store.create(repeat,player,"Tester",10,"replace","a","b",new byte[]{1},1,first,128,5));
        check(await(store.resolve(repeat,"cancel")),"queued refund cancelled");await(store.state(repeat,"WAITING","stale"));
        check(await(store.get(repeat)).state().equals("CANCELLED"),"stale waiting cannot resurrect cancellation");
        String interrupted=id();await(store.create(interrupted,player,"Tester",11,"replace","a","b",new byte[]{8},0,"",128,5));await(store.prepare(interrupted,new byte[]{9},new byte[]{10}));
        // Closing and immediately reopening must fence all old journal work before recovery reads.
        store.close();AxirStore restarted=new AxirStore(file);await(restarted.ready());
        check(await(restarted.get(interrupted)).state().equals("REVIEW"),"restart never replays interrupted apply");
        check(!await(restarted.resolve(interrupted,"retry")),"ambiguous apply requires explicit resolution");
        check(await(restarted.latestCompleted(player)).id().equals(interrupted),"receipt audit does not fall back through older DONE history");
        check(await(restarted.resolve(interrupted,"delivered")),"review can be marked delivered");
        check(await(restarted.get(interrupted)).detail().equals("Resolved by staff"),"manual resolution suppresses repeated receipt ambiguity");
        String queued=id();await(restarted.create(queued,player,"Tester",12,"shulkers","a","b",new byte[]{1},0,"",128,5));
        check(!await(restarted.resolve(queued,"delivered")),"cannot mark untouched queue delivered");
        int before=await(restarted.notices()).size();await(restarted.state(queued,"WAITING","Full inventory"));int changed=await(restarted.notices()).size();await(restarted.state(queued,"WAITING","Full inventory"));check(await(restarted.notices()).size()==changed&&changed>before,"identical wait state does not spam notifications");
        List<AxirStore.Notice> notices=await(restarted.notices());long bad=notices.getFirst().id();await(restarted.failedNotice(bad));check(await(restarted.notices()).stream().noneMatch(n->n.id()==bad),"failed notification backs off without blocking others");
        await(restarted.sent(notices.getLast().id()));check(await(restarted.notices()).stream().noneMatch(n->n.id()==notices.getLast().id()),"notification retry does not redeliver items");
        try(Connection lock=DriverManager.getConnection("jdbc:sqlite:"+file);Statement statement=lock.createStatement()){
            statement.execute("BEGIN IMMEDIATE");long start=System.nanoTime();var waiting=restarted.state(queued,"WAITING","Locked DB");check(System.nanoTime()-start<100_000_000L,"SQLite contention never waits on caller");statement.execute("COMMIT");await(waiting);
        }
        // Per-player limits are atomic even with concurrent submissions.
        UUID limited=UUID.randomUUID();List<CompletableFuture<AxirStore.Job>> attempts=new ArrayList<>();for(int i=0;i<8;i++)attempts.add(restarted.create(id(),limited,"Limited",100+i,"replace","a","b",new byte[]{1},0,"",128,2));int success=0;for(var f:attempts)try{await(f);success++;}catch(Exception expected){}check(success==2,"per-player cap enforced transactionally");
        UUID reviewOwner=UUID.randomUUID();String review=id();await(restarted.create(review,reviewOwner,"Review",90,"replace","a","b",new byte[]{1},0,"",128,5));await(restarted.prepare(review,new byte[]{2},new byte[]{3}));await(restarted.state(review,"REVIEW","Uncertain"));
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+file);PreparedStatement s=c.prepareStatement("UPDATE jobs SET created=? WHERE id IN (?,?)")){s.setLong(1,System.currentTimeMillis()-TimeUnit.DAYS.toMillis(5));s.setString(2,first);s.setString(3,review);s.executeUpdate();}
        await(restarted.archive(1));check(await(restarted.get(first)).payload().length==0&&await(restarted.safety(first,player))==null,"completed safety/payload expires according to retention");check(await(restarted.proof(player,10)).count()==1,"archiving preserves repeat proof");check(Arrays.equals(await(restarted.safety(review,reviewOwner)),new byte[]{2}),"unresolved REVIEW safety never auto-expires");
        String noSafety=id();await(restarted.create(noSafety,player,"Tester",98,"replace","a","b",new byte[]{1},0,"",128,5));await(restarted.state(noSafety,"REVIEW","Invalid snapshot"));check(await(restarted.resolve(noSafety,"delivered")),"staff can resolve a reviewed external delivery");check(await(restarted.latestCompleted(player)).id().equals(noSafety),"manual resolution without safety image remains receipt audit head");
        UUID reordered=UUID.randomUUID();String older=id(),newer=id();await(restarted.create(older,reordered,"Ordering",1,"replace","a","b",new byte[]{1},0,"",128,5));await(restarted.create(newer,reordered,"Ordering",2,"replace","a","b",new byte[]{1},0,"",128,5));await(restarted.prepare(newer,new byte[]{1},new byte[]{2}));await(restarted.state(newer,"DONE","Delivered."));await(restarted.prepare(older,new byte[]{2},new byte[]{3}));await(restarted.state(older,"DONE","Delivered."));check(await(restarted.latestCompleted(reordered)).id().equals(older),"receipt audit follows application order rather than queue creation order");
        String cancelled=id();await(restarted.create(cancelled,reordered,"Ordering",3,"replace","a","b",new byte[]{1},0,"",128,5));await(restarted.prepare(cancelled,new byte[]{3},new byte[]{4}));await(restarted.state(cancelled,"REVIEW","Interrupted before mutation"));await(restarted.resolve(cancelled,"cancel"));check(await(restarted.latestCompleted(reordered)).id().equals(older),"confirmed-not-delivered cancellation does not mask previous delivered receipt");
        restarted.close();AxirStore reopened=new AxirStore(file);await(reopened.ready());check(await(reopened.get(queued)).state().equals("WAITING"),"offline/full refunds survive reload");check(await(reopened.get(first)).state().equals("DONE"),"completed operation remains completed on restart");reopened.close();
    }
    private static void configuration()throws Exception{
        Path file=Files.createTempFile("axir-config-",".yml");Files.writeString(file,"guild-id: '123456789012345678'\nallowed-role-ids: ['223456789012345678']\nallowed-user-ids: ['323456789012345678']\n");AxirConfig config=AxirConfig.read(file,true);
        check(config.allowed("123456789012345678","323456789012345678",List.of()),"explicit user allowlist grants access");check(config.allowed("123456789012345678","423456789012345678",List.of("223456789012345678")),"role allowlist grants access");check(!config.allowed("123456789012345678","423456789012345678",List.of()),"unlisted administrator has no implicit bypass");check(!config.allowed("999999999999999999","323456789012345678",List.of()),"guild gate cannot be bypassed by user allowlist");check(!AxirConfig.read(file,false).enabled(),"module remains disabled by default flag");Files.writeString(file,"guild-id: '123456789012345678'\nallowed-role-ids: []\nallowed-user-ids: []\n");check(!AxirConfig.read(file,true).enabled(),"empty allowlists fail closed");
    }
    private static ItemStack item(String identity,Material material,int amount,ItemStack[] contents){
        ItemStack stack=mock(ItemStack.class);AtomicInteger quantity=new AtomicInteger(amount);identities.put(stack,identity);when(stack.getType()).thenReturn(material);when(stack.getAmount()).thenAnswer(c->quantity.get());when(stack.getMaxStackSize()).thenReturn(material==Material.SHULKER_BOX?1:64);doAnswer(c->{quantity.set(c.getArgument(0));return null;}).when(stack).setAmount(anyInt());when(stack.isSimilar(any(ItemStack.class))).thenAnswer(c->identity.equals(identities.get(c.getArgument(0))));
        ItemMeta meta;
        if(contents!=null){BlockStateMeta block=mock(BlockStateMeta.class);ShulkerBox box=mock(ShulkerBox.class);Inventory inv=mock(Inventory.class);AtomicReference<ItemStack[]> stored=new AtomicReference<>(AxirItems.copy(contents));when(box.getInventory()).thenReturn(inv);when(inv.getContents()).thenAnswer(c->AxirItems.copy(stored.get()));doAnswer(c->{stored.set(AxirItems.copy(c.getArgument(0)));return null;}).when(inv).setContents(any(ItemStack[].class));when(block.getBlockState()).thenReturn(box);meta=block;when(stack.clone()).thenAnswer(c->item(identity,material,quantity.get(),stored.get()));}
        else{meta=mock(ItemMeta.class);when(stack.clone()).thenAnswer(c->item(identity,material,quantity.get(),null));}
        when(meta.getPersistentDataContainer()).thenReturn(mock(PersistentDataContainer.class));when(stack.getItemMeta()).thenReturn(meta);when(stack.getEnchantments()).thenReturn(Map.of());return stack;
    }
    private static void items(){
        ItemStack[] root=new ItemStack[41];root[6]=item("box",Material.SHULKER_BOX,1,new ItemStack[]{item("diamonds",Material.DIAMOND,20,null),item("pearls",Material.ENDER_PEARL,16,null)});root[10]=item("stone",Material.STONE,64,null);
        check(AxirItems.label(root,"6/1").equals("Hotbar 7 • Shulker Box › Slot 2"),"human-readable item path preserves actual canonical slot");
        ItemStack[] filtered=AxirItems.filtered(root,Set.of("6/1"));check(AxirItems.children(filtered[6])[1]==null,"inner item excluded");check(AxirItems.children(filtered[6])[0].getAmount()==20,"other inner metadata/quantity retained");check(AxirItems.children(root[6])[1]!=null,"source AxIR snapshot never mutated");
        check(AxirItems.filtered(root,Set.of("6","6/0"))[6]==null,"parent exclusion dominates descendants");
        check(AxirItems.excluded(Set.of("6"),"6/0/1"),"inherited exclusion detected");check(!AxirItems.excluded(Set.of("6"),"16/0"),"path prefix cannot collide with another root slot");
        check(!AxirItems.hasIncluded(root,Set.of("6","10")),"all root exclusions disable delivery");
        ItemStack[] expanded=Arrays.copyOf(root,43);
        check(AxirItems.playerSnapshot(expanded).length==41&&AxirItems.playerSnapshot(expanded)[6]!=null,"1.21.11 43-slot inventory normalized without losing managed items");
        expanded[41]=item("reserved",Material.SADDLE,1,null);
        try{AxirItems.playerSnapshot(expanded);throw new AssertionError("unsupported equipment discarded");}catch(IllegalArgumentException expected){checks++;}
        ItemStack[] applied=AxirItems.scopedContents(expanded,new ItemStack[41]);check(applied.length==43&&applied[6]==null&&applied[41].getType()==Material.SADDLE,"scoped replacement preserves unmanaged extra equipment");
        check(AxirItems.views(root,"6",Set.of("6")).stream().allMatch(AxirItems.View::excluded),"shulker UI shows inherited exclusions");
        ItemStack[] current=new ItemStack[41];for(int n=0;n<36;n++)current[n]=item("stone",Material.STONE,64,null);current[0]=item("diamond",Material.DIAMOND,60,null);current[36]=item("boots",Material.NETHERITE_BOOTS,1,null);
        check(AxirItems.merge(current,new ItemStack[]{item("diamond",Material.DIAMOND,5,null)})==null,"overflow rejected atomically");check(current[0].getAmount()==60,"failed merge does not mutate inventory");
        var merged=AxirItems.merge(current,new ItemStack[]{item("diamond",Material.DIAMOND,4,null)});check(merged[0].getAmount()==64&&merged[36].getType()==Material.NETHERITE_BOOTS,"merge fills storage and preserves armor");
        try{AxirItems.playerSnapshot(new ItemStack[27]);throw new AssertionError("EnderChest accepted");}catch(IllegalArgumentException expected){checks++;}
    }
    private static void ui()throws Exception{
        selectorDetails();
        messageEdits();
        AxirDiscord discord=mock(AxirDiscord.class,CALLS_REAL_METHODS);Class<?> type=Class.forName(AxirDiscord.class.getName()+"$Session");Constructor<?> ctor=type.getDeclaredConstructors()[0];ctor.setAccessible(true);Object s=ctor.newInstance("123456789012345678",new AxirBridge.Identity(UUID.randomUUID(),"Tester"),null,System.currentTimeMillis()+60000);
        Method rows=AxirDiscord.class.getDeclaredMethod("rows",type);rows.setAccessible(true);Method embed=AxirDiscord.class.getDeclaredMethod("embed",type,boolean.class);embed.setAccessible(true);
        Map<String,Integer> categories=new LinkedHashMap<>();categories.put("ALL",60);for(int n=0;n<60;n++)categories.put("CATEGORY_"+n,1);set(s,"categories",categories);assertRows(rows.invoke(discord,s),"categories");
        ItemStack[] items=new ItemStack[41];for(int n=0;n<41;n++)items[n]=item("item"+n,Material.DIAMOND,1,null);set(s,"items",items);set(s,"category","ALL");set(s,"backup",new AxirBridge.Backup(1,UUID.randomUUID(),"Tester","DEATH",System.currentTimeMillis(),"ENTITY_ATTACK (Opponent)","world",5));set(s,"saves",new AxirBridge.Page(List.of((AxirBridge.Backup)get(s,"backup")),1,0));
        assertRows(rows.invoke(discord,s),"inventory with 41 items");
        var message=(github.scarsz.discordsrv.dependencies.jda.api.entities.MessageEmbed)embed.invoke(discord,s,true);check(message.getFields().stream().anyMatch(f->"Cause of Death".equals(f.getName())&&f.getValue().contains("Opponent")),"recorded killer is displayed");check(message.getFields().stream().anyMatch(f->f.getValue().contains("Coordinates hidden")),"saved coordinates not displayed");
        set(s,"history",List.of(new AxirStore.Job(id(),UUID.randomUUID(),"Tester",1,"replace","a","b",null,"REVIEW","Interrupted",1)));set(s,"job",((List<AxirStore.Job>)get(s,"history")).getFirst().id());assertRows(rows.invoke(discord,s),"manual-review history");
    }
    private static void messageEdits(){
        var channel=mock(github.scarsz.discordsrv.dependencies.jda.api.entities.TextChannel.class,CALLS_REAL_METHODS);
        String id="123456789012345678";
        var api=mock(github.scarsz.discordsrv.dependencies.jda.internal.JDAImpl.class);
        var self=mock(github.scarsz.discordsrv.dependencies.jda.api.entities.SelfUser.class);when(api.getSelfUser()).thenReturn(self);when(self.getAllowedFileSize()).thenReturn(8388608L);
        doReturn(api).when(channel).getJDA();
        doReturn("223456789012345678").when(channel).getId();
        doReturn(github.scarsz.discordsrv.dependencies.jda.api.entities.ChannelType.TEXT).when(channel).getType();
        var guild=mock(github.scarsz.discordsrv.dependencies.jda.api.entities.Guild.class);var member=mock(github.scarsz.discordsrv.dependencies.jda.api.entities.Member.class);
        doReturn(guild).when(channel).getGuild();when(guild.getSelfMember()).thenReturn(member);
        when(member.hasAccess(channel)).thenReturn(true);
        when(member.hasPermission(eq(channel),any(github.scarsz.discordsrv.dependencies.jda.api.Permission[].class))).thenReturn(true);
        var embed=new github.scarsz.discordsrv.dependencies.jda.api.EmbedBuilder().setTitle("Inventory preview").build();
        var action=AxirDiscord.editPreview(channel,id,embed,List.of(),new byte[]{1,2});
        check(action.isEdit()&&!action.isEmpty(),"real JDA embed-edit factory accepts preview with attachment");
        verify(channel,never()).editMessageById(anyString(),any(CharSequence.class));
        try{channel.editMessageById(id,"");throw new AssertionError("empty edit accepted");}catch(IllegalArgumentException expected){checks++;}
    }
    public static final class LookupBackend {
        final Path db;final UUID selected;int nameCalls;Thread lookupThread;
        LookupBackend(Path db,UUID selected){this.db=db;this.selected=selected;}
        public Connection getConnection()throws SQLException{return DriverManager.getConnection("jdbc:sqlite:"+db);}
        public UUID getUUID(String input){nameCalls++;lookupThread=Thread.currentThread();return input.equalsIgnoreCase("Cerberooz")?selected:null;}
        public void saveInventory(ItemStack[] items,org.bukkit.entity.Player player,String reason,String cause){}
        public ItemStack[] getItemsFromBackup(int id){return null;}
    }
    public static final class SerialQueue implements AutoCloseable {
        final ExecutorService executor=Executors.newSingleThreadExecutor();
        public void submit(Runnable task){executor.execute(task);}
        public void close(){executor.shutdown();}
    }
    private static void bridgeLookup()throws Exception{
        Path db=Files.createTempDirectory("axir-name-lookup-").resolve("axir.db");UUID first=UUID.randomUUID(),selected=UUID.randomUUID();
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+db);Statement s=c.createStatement()){
            s.execute("CREATE TABLE axir_users(id INTEGER PRIMARY KEY,uuid TEXT,name TEXT)");s.execute("CREATE TABLE axir_reasons(id INTEGER,reason TEXT)");s.execute("CREATE TABLE axir_worlds(id INTEGER,name TEXT)");s.execute("CREATE TABLE axir_backups(id INTEGER,userId INTEGER,reasonId INTEGER,worldId INTEGER,time INTEGER,cause TEXT,inventoryId INTEGER)");
            try(PreparedStatement insert=c.prepareStatement("INSERT INTO axir_users VALUES(?,?,?)")){insert.setInt(1,1);insert.setString(2,first.toString());insert.setString(3,"Cerberooz");insert.executeUpdate();insert.setInt(1,2);insert.setString(2,selected.toString());insert.executeUpdate();}
        }
        LookupBackend backend=new LookupBackend(db,selected);var dependency=mock(org.bukkit.plugin.Plugin.class);when(dependency.isEnabled()).thenReturn(true);
        try(SerialQueue queue=new SerialQueue();AxirBridge bridge=new AxirBridge(dependency,new Object[]{backend,queue},2097152)){
            check(await(bridge.resolve("Cerberooz")).uuid().equals(selected),"duplicate username follows AxIR resolver instead of rejecting or picking another record");
            check(await(bridge.resolve(" cErBeRoOz ")).uuid().equals(selected),"AxIR case-insensitive resolver and whitespace handling retained");
            check(backend.lookupThread!=Thread.currentThread(),"AxIR name lookup stays on serial database queue");
            int calls=backend.nameCalls;check(await(bridge.resolve(first.toString())).uuid().equals(first)&&backend.nameCalls==calls,"explicit UUID selects historical record without name resolution");
            try{await(bridge.resolve("Missing"));throw new AssertionError("unknown player accepted");}catch(ExecutionException expected){check(expected.getCause() instanceof AxirBridge.PlayerNotFound,"missing player distinct from database failure");}
        }
    }
    private static void selectorDetails(){
        UUID owner=UUID.randomUUID();long time=java.time.Instant.parse("2026-11-02T02:40:00Z").toEpochMilli();
        var death=AxirDiscord.saveOption(new AxirBridge.Backup(4821,owner,"Tester","DEATH",time,"ENTITY_ATTACK (Opponent)","world",5));
        check(death.getLabel().contains("Death: Entity Attack (Opponent)"),"collapsed selector includes death cause and preserves killer casing");
        check(death.getDescription().equals("Cause of Death: Entity Attack (Opponent)"),"expanded selector describes death cause");
        check(death.getLabel().endsWith("02 Nov 2026 02:40 UTC")&&death.getValue().equals("4821"),"selector keeps timestamp, timezone and stable backup ID");
        var world=AxirDiscord.saveOption(new AxirBridge.Backup(4822,owner,"Tester","WORLD_CHANGE",time,"World_AS -> world_nether", "world_nether",6));
        check(world.getLabel().contains("World_AS → world_nether"),"world change selector preserves both actual world names");
        check(world.getDescription().equals("Worlds: World_AS → world_nether"),"expanded world change selector shows source and destination");
        var mode=AxirDiscord.saveOption(new AxirBridge.Backup(4823,owner,"Tester","GAMEMODE_CHANGE",time,"SURVIVAL -> CREATIVE","world",7));
        check(mode.getLabel().contains("Survival → Creative"),"game mode change selector shows both game modes");
        var container=AxirDiscord.saveOption(new AxirBridge.Backup(4824,owner,"Tester","CONTAINER_CLOSE",time,"BARREL","world",8));
        check(container.getDescription().equals("Container: Barrel"),"container close selector names the container type");
        var missing=AxirDiscord.saveOption(new AxirBridge.Backup(4825,owner,"Tester","WORLD_CHANGE",time,null,"world",9));
        check(missing.getLabel().contains("Transition not recorded"),"missing transition is never inferred from the snapshot world");
        var longCause=AxirDiscord.saveOption(new AxirBridge.Backup(4826,owner,"Tester","DEATH",time,"CUSTOM_".repeat(60),"world",10));
        check(longCause.getLabel().length()<=100&&longCause.getDescription().length()<=100&&longCause.getLabel().endsWith(" UTC"),"long metadata respects Discord limits without removing timestamp");
        var manual=AxirDiscord.saveOption(new AxirBridge.Backup(4827,owner,"Tester","MANUAL",time,"StrafeDiscord:private-operation-token","world",11));
        check(manual.getDescription().equals("Details: Saved by Discord staff"),"internal save correlation marker stays hidden");
    }
    private static void delivery()throws Exception{
        var plugin=mock(cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore.class);when(plugin.isEnabled()).thenReturn(true);when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("AXIR-verification"));
        var battles=mock(cerberooz.cerberooz.strafeSMPCore.battle.BattleService.class);when(plugin.getBattles()).thenReturn(battles);
        AxirStore store=new AxirStore(Files.createTempDirectory("axir-delivery-").resolve("refunds.db"));await(store.ready());
        AxirModule module=mock(AxirModule.class,CALLS_REAL_METHODS);set(module,"plugin",plugin);set(module,"config",new AxirConfig(true,"123456789012345678",Set.of(),Set.of("223456789012345678"),20,600,128,5,2097152,33554432,16,90));set(module,"store",store);set(module,"pending",List.of());set(module,"uncertainWrites",new HashMap<>());
        var bridge=mock(AxirBridge.class);when(bridge.available()).thenReturn(true);set(module,"bridge",bridge);
        var discord=mock(AxirDiscord.class);when(discord.connected()).thenReturn(true);set(module,"discord",discord);
        Queue<Runnable> callbacks=new ConcurrentLinkedQueue<>();Thread main=Thread.currentThread();
        doAnswer(c->{Runnable action=c.getArgument(0);if(Thread.currentThread()==main)action.run();else callbacks.add(action);return null;}).when(module).main(any(Runnable.class));
        UUID id=UUID.randomUUID();PlayerInventory inventory=mock(PlayerInventory.class);org.bukkit.entity.Player player=mock(org.bukkit.entity.Player.class);when(player.getUniqueId()).thenReturn(id);when(player.isOnline()).thenReturn(true);when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);when(player.getInventory()).thenReturn(inventory);when(player.getPersistentDataContainer()).thenReturn(mock(PersistentDataContainer.class));when(battles.canRestoreInventory(player)).thenReturn(true);
        var view=mock(InventoryView.class);Inventory top=mock(Inventory.class);when(player.getOpenInventory()).thenReturn(view);when(view.getTopInventory()).thenReturn(top);org.bukkit.event.inventory.InventoryType crafting=org.bukkit.event.inventory.InventoryType.CRAFTING;when(top.getType()).thenReturn(crafting);
        AtomicReference<ItemStack[]> current=new AtomicReference<>(new ItemStack[43]);when(inventory.getContents()).thenAnswer(c->current.get());AtomicInteger applications=new AtomicInteger();doAnswer(c->{current.set(c.getArgument(0));applications.incrementAndGet();check(Thread.currentThread()==main,"inventory application runs on main");return null;}).when(inventory).setContents(any(ItemStack[].class));
        AtomicReference<java.util.function.Consumer<Boolean>> authorization=new AtomicReference<>();doAnswer(c->{authorization.set(c.getArgument(1));return null;}).when(discord).authorize(anyString(),any());
        ItemStack[] payload=new ItemStack[41];payload[0]=item("refund",Material.DIAMOND,5,null);
        Method prepare=AxirModule.class.getDeclaredMethod("prepare",AxirStore.Job.class,org.bukkit.entity.Player.class);prepare.setAccessible(true);
        try(var bukkit=mockStatic(Bukkit.class);var serialization=mockStatic(AxirItems.class,CALLS_REAL_METHODS)){
            bukkit.when(()->Bukkit.getPlayer(id)).thenReturn(player);bukkit.when(Bukkit::getPluginManager).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
            serialization.when(()->AxirItems.decode(any(byte[].class),anyInt())).thenReturn(payload);
            serialization.when(()->AxirItems.encode(any(ItemStack[].class),anyInt())).thenReturn(new byte[]{7});
            String job=id();var row=await(store.create(job,id,"Tester",1,"replace","223456789012345678","323456789012345678",new byte[]{1},0,"",128,5));set(module,"delivering",true);prepare.invoke(module,row,player);pump(callbacks,()->authorization.get()!=null);
            check(await(store.get(job)).state().equals("APPLYING")&&await(store.safety(job,id))!=null,"safety copy is durable before fresh authorization/application");
            current.get()[1]=item("changed",Material.EMERALD,1,null);authorization.getAndSet(null).accept(true);pump(callbacks,()->!bool(module,"delivering"));
            check(applications.get()==0&&await(store.get(job)).state().equals("WAITING"),"inventory mutation during async claim cancels apply");
            current.set(new ItemStack[43]);set(module,"delivering",true);prepare.invoke(module,await(store.get(job)),player);pump(callbacks,()->authorization.get()!=null);authorization.getAndSet(null).accept(false);pump(callbacks,()->!bool(module,"delivering"));check(applications.get()==0&&await(store.get(job)).state().equals("WAITING"),"revoked role prevents inventory application");
            set(module,"delivering",true);prepare.invoke(module,await(store.get(job)),player);pump(callbacks,()->authorization.get()!=null);when(discord.connected()).thenReturn(false);authorization.getAndSet(null).accept(true);pump(callbacks,()->!bool(module,"delivering"));check(applications.get()==0&&await(store.get(job)).state().equals("WAITING"),"disconnect after claim releases journal ownership");when(discord.connected()).thenReturn(true);
            set(module,"delivering",true);prepare.invoke(module,await(store.get(job)),player);pump(callbacks,()->authorization.get()!=null);authorization.getAndSet(null).accept(true);pump(callbacks,()->!bool(module,"delivering"));check(applications.get()==1&&current.get().length==43&&current.get()[0].getAmount()==5&&await(store.get(job)).state().equals("DONE"),"checked replacement applies once on 43-slot server and commits delivery");
            verify(player,never()).getEnderChest();
            String busy=id();var busyRow=await(store.create(busy,id,"Tester",2,"replace","a","b",new byte[]{1},0,"",128,5));when(battles.canRestoreInventory(player)).thenReturn(false);prepare.invoke(module,busyRow,player);check(applications.get()==1,"match/queue/recovery gate prevents application");when(battles.canRestoreInventory(player)).thenReturn(true);
            bukkit.when(()->Bukkit.getPlayer(id)).thenReturn(mock(org.bukkit.entity.Player.class));prepare.invoke(module,busyRow,player);check(applications.get()==1,"reconnected player session cannot inherit stale apply");
        }finally{store.close();}
    }
    private static boolean bool(Object o,String field){try{return (boolean)get(o,field);}catch(Exception e){throw new RuntimeException(e);}}
    private static void pump(Queue<Runnable> queue,java.util.function.BooleanSupplier condition)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(!condition.getAsBoolean()){Runnable r;while((r=queue.poll())!=null)r.run();if(System.nanoTime()>end)throw new AssertionError("async callback timed out");Thread.sleep(2);}Runnable r;while((r=queue.poll())!=null)r.run();}
    private static void assertRows(Object value,String label){List<github.scarsz.discordsrv.dependencies.jda.api.interactions.components.ActionRow> rows=(List)value;check(rows.size()<=5,label+" respects 5 action rows");for(var row:rows)for(var component:row.getComponents())if(component instanceof github.scarsz.discordsrv.dependencies.jda.api.interactions.components.selections.SelectionMenu menu)check(menu.getOptions().size()<=25,label+" selector respects 25 options");}
    private static void images()throws Exception{
        Path output=Path.of("artifacts/axir");Files.createDirectories(output);AxirRenderer renderer=new AxirRenderer(Files.createTempDirectory("axir-icons-"),1024*1024,2);
        List<AxirItems.View> items=List.of(new AxirItems.View("0","Diamond Sword","Diamond Sword",1,"1500 / 1561",List.of("Sharpness 5"),List.of(),"diamond_sword",false,-1),new AxirItems.View("6","Purple Shulker Box","Purple Shulker Box",1,"",List.of(),List.of(),"purple_shulker_box",false,8),new AxirItems.View("10","Golden Apple","Golden Apple",16,"",List.of(),List.of(),"golden_apple",false,-1),new AxirItems.View("39","Netherite Helmet","Netherite Helmet",1,"",List.of(),List.of(),"netherite_helmet",false,-1));
        var scene=new AxirRenderer.Scene("test","Tester","316","Death","02 Nov 2026 12:30 UTC","","",items);byte[] root=await(renderer.render(scene));Files.write(output.resolve("inventory.png"),root);var image=javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(root));check(image.getWidth()==528&&image.getHeight()==498,"classic inventory render dimensions");check(Arrays.equals(root,await(renderer.render(scene))),"PNG cache reused");
        var inner=new AxirRenderer.Scene("inner","Tester","316","Death","UTC","","6",List.of(new AxirItems.View("6/0","Diamond","Diamond",64,"",List.of(),List.of(),"diamond",true,-1)));byte[] bytes=await(renderer.render(inner));Files.write(output.resolve("shulker.png"),bytes);check(javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes)).getHeight()==228,"shulker render dimensions");renderer.close();
    }
    private static void set(Object o,String name,Object value)throws Exception{Field f=o.getClass().getDeclaredField(name);f.setAccessible(true);f.set(o,value);}
    private static Object get(Object o,String name)throws Exception{Field f=o.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(o);}
    private static String id(){return UUID.randomUUID().toString().replace("-","");}
    private static <T>T await(CompletableFuture<T> future)throws Exception{return future.get(15,TimeUnit.SECONDS);}
    private static void fail(CompletableFuture<?> future,String label)throws Exception{try{await(future);throw new AssertionError(label);}catch(ExecutionException expected){checks++;}}
    private static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);checks++;}
}
