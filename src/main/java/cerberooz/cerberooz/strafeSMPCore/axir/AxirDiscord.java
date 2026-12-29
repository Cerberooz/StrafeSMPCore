package cerberooz.cerberooz.strafeSMPCore.axir;

import github.scarsz.discordsrv.DiscordSRV;
import github.scarsz.discordsrv.api.commands.*;
import github.scarsz.discordsrv.dependencies.jda.api.*;
import github.scarsz.discordsrv.dependencies.jda.api.entities.*;
import github.scarsz.discordsrv.dependencies.jda.api.events.interaction.*;
import github.scarsz.discordsrv.dependencies.jda.api.hooks.ListenerAdapter;
import github.scarsz.discordsrv.dependencies.jda.api.interactions.InteractionHook;
import github.scarsz.discordsrv.dependencies.jda.api.interactions.commands.OptionType;
import github.scarsz.discordsrv.dependencies.jda.api.interactions.commands.build.*;
import github.scarsz.discordsrv.dependencies.jda.api.interactions.components.*;
import github.scarsz.discordsrv.dependencies.jda.api.interactions.components.selections.SelectionMenu;
import github.scarsz.discordsrv.dependencies.jda.api.interactions.components.selections.SelectOption;
import github.scarsz.discordsrv.dependencies.jda.api.requests.restaction.MessageAction;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import java.awt.Color;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Optional shaded-JDA boundary. Browser state is main-thread confined; REST and database calls never block. */
public final class AxirDiscord extends ListenerAdapter implements SlashCommandProvider,AutoCloseable {
    private final AxirModule module;
    private JDA jda,registeredJda;private volatile boolean closed;private boolean registered;private int authInFlight,ticks;
    private boolean flushing;
    private final Set<Long> sending=new HashSet<>();
    private final Map<String,Session> sessions=new LinkedHashMap<>();
    private final Map<String,Confirm> confirmations=new HashMap<>();
    private final Map<String,Long> rates=new HashMap<>();
    private final Set<InteractionHook> saving=new HashSet<>();
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm").withZone(ZoneOffset.UTC);
    private static final class Session {
        final String id=token();final String channel;final AxirBridge.Identity player;final InteractionHook initial;
        String message="",category="",container="",selected="",skin="",notice="";int version,page,categoryPage,itemPage;long expires;boolean busy,safety;
        Map<String,Integer> categories=Map.of();AxirBridge.Page saves;AxirBridge.Backup backup;ItemStack[] items;Set<String> excluded=new HashSet<>();
        List<AxirStore.Job> history;String job="";
        Session(String channel,AxirBridge.Identity player,InteractionHook initial,long expires){this.channel=channel;this.player=player;this.initial=initial;this.expires=expires;}
    }
    private record Confirm(String id,String owner,String session,int version,String channel,UUID player,String name,int backup,String mode,byte[] payload,int repeats,String previous,String job,String action,long expires) { }
    AxirDiscord(AxirModule module){this.module=module;attach();}
    private void attach(){JDA current=DiscordSRV.getPlugin().getJda();if(current!=jda){if(jda!=null)jda.removeEventListener(this);jda=current;if(jda!=null)jda.addEventListener(this);}
        if(connected()&&registeredJda!=jda){if(!registered){DiscordSRV.api.addSlashCommandProvider(this);registered=true;}registeredJda=jda;DiscordSRV.api.updateSlashCommands();}
    }
    boolean connected(){return !closed&&jda!=null&&jda.getStatus()==JDA.Status.CONNECTED;}
    @Override public Set<PluginSlashCommand> getSlashCommands(){
        CommandData command=new CommandData("axir","Browse and refund saved player inventories").addSubcommands(
            new SubcommandData("view","Browse inventory saves").addOption(OptionType.STRING,"username","Player name or UUID",true),
            new SubcommandData("save","Save an online player's inventory").addOption(OptionType.STRING,"username","Online player name",true));
        return Set.of(new PluginSlashCommand(module.plugin,command,module.config.guild()));
    }
    @SlashCommand(path="axir/*",deferReply=false)
    public void command(SlashCommandEvent event){
        event.deferReply(false).queue(hook->module.main(()->{
            if(closed||event.getGuild()==null||!event.getGuild().getId().equals(module.config.guild())){error(hook,"Use this command in the configured server.");return;}
            if(!connected()){error(hook,"Discord is reconnecting. Try again shortly.");return;}
            if(jda.getTextChannelById(event.getChannel().getId())==null){error(hook,"Use a server text channel. This DiscordSRV version cannot manage browsers in threads.");return;}
            if(!rate(event.getUser().getId())){error(hook,"Please wait a moment.");return;}
            authorize(event.getUser().getId(),allowed->{if(!allowed){error(hook,"You are not allowed to use AXIR.");return;}
                if(!module.active()){error(hook,"AXIR is unavailable.");return;}
                if(sessions.size()+saving.size()>=module.config.sessions()){error(hook,"Too many open browsers. Try again shortly.");return;}
                saving.add(hook);
                String name=Objects.requireNonNull(event.getOption("username")).getAsString();
                if("save".equals(event.getSubcommandName()))save(event.getChannel().getId(),name,hook);
                else module.finish(module.bridge.resolve(name),(identity,e)->{if(e!=null){Throwable cause=rootCause(e);if(cause instanceof AxirBridge.PlayerNotFound)error(hook,"Player not found in AxInventoryRestore.");else{module.warn("AXIR player lookup failed",e);error(hook,"AxIR lookup failed. Check the server console and try again.");}}else open(event.getChannel().getId(),identity,hook,null);});
            });
        }),ignored->{});
    }
    private boolean rate(String actor){long now=System.currentTimeMillis();if(rates.size()>1000)rates.entrySet().removeIf(e->now-e.getValue()>60000);Long previous=rates.put(actor,now);return previous==null||now-previous>=750;}
    void authorize(String actor,Consumer<Boolean> callback){
        if(!connected()||authInFlight>=32){callback.accept(false);return;}Guild guild=jda.getGuildById(module.config.guild());if(guild==null){callback.accept(false);return;}
        authInFlight++;
        // JDA 4's second argument is useCache; false fetches current role membership.
        module.finish(guild.retrieveMemberById(actor,false).submit().orTimeout(8,TimeUnit.SECONDS),(member,e)->{
            authInFlight--;callback.accept(!closed&&connected()&&e==null&&member!=null&&module.config.allowed(guild.getId(),actor,member.getRoles().stream().map(Role::getId).toList()));
        });
    }
    private void save(String channel,String name,InteractionHook hook){
        Player player=Bukkit.getPlayerExact(name);if(player==null){error(hook,"That player must be online to save.");return;}
        String cause="StrafeDiscord:"+UUID.randomUUID();AxirBridge adapter=module.bridge;
        try{ItemStack[] captured=AxirItems.copy(player.getInventory().getContents());AxirItems.playerSnapshot(captured);module.bridge.requestSave(player,captured,cause);saving.add(hook);hook.editOriginal("Saving inventory…").queue(null,ignored->{});pollSave(channel,new AxirBridge.Identity(player.getUniqueId(),player.getName()),cause,adapter,hook,0);}catch(Exception e){saving.remove(hook);module.warn("AXIR inventory save failed",e);error(hook,"Inventory could not be saved. Check the server console.");}
    }
    private void pollSave(String channel,AxirBridge.Identity identity,String cause,AxirBridge adapter,InteractionHook hook,int attempt){
        if(closed||adapter!=module.bridge){saving.remove(hook);error(hook,"Save preview interrupted. Use /axir view to check recent saves.");return;}
        module.finish(adapter.findSave(identity.uuid(),cause),(backup,e)->{
            if(backup!=null){saving.remove(hook);open(channel,identity,hook,backup);return;}
            if(e!=null||attempt>=12){saving.remove(hook);error(hook,"Save not confirmed. AxIR may have rejected the save; check its permissions and console.");return;}
            Bukkit.getScheduler().runTaskLater(module.plugin,()->{if(!closed)pollSave(channel,identity,cause,adapter,hook,attempt+1);},10);
        });
    }
    private void open(String channel,AxirBridge.Identity identity,InteractionHook hook,AxirBridge.Backup saved){
        saving.remove(hook);
        if(sessions.size()>=module.config.sessions()){error(hook,"Browser limit reached. Run /axir view again shortly.");return;}
        Session s=new Session(channel,identity,hook,System.currentTimeMillis()+module.config.sessionSeconds()*1000L);sessions.put(s.id,s);s.busy=true;
        if(module.plugin.getAccountService()!=null){
            module.finish(module.plugin.getAccountService().getOrRefreshSkin(identity.uuid()).copy().completeOnTimeout(null,2,TimeUnit.SECONDS),(skin,e)->{if(!valid(s))return;if(skin!=null)s.skin=skin.textureUrl();start(s,saved);});
        }else start(s,saved);
    }
    private void start(Session s,AxirBridge.Backup saved){
        if(saved==null)categories(s);else{s.category="ALL";s.notice="Inventory saved — #"+saved.id();module.finish(module.bridge.page(s.player.uuid(),"ALL",0),(page,e)->{if(!valid(s))return;if(e!=null)failed(s,e);else{s.saves=page;load(s,saved.id());}});}
    }
    private boolean valid(Session s){return !closed&&sessions.get(s.id)==s&&s.expires>System.currentTimeMillis();}
    private void categories(Session s){s.category="";s.safety=false;s.history=null;s.backup=null;s.items=null;s.excluded.clear();s.container="";s.selected="";s.categoryPage=0;
        module.finish(module.bridge.categories(s.player.uuid()),(categories,e)->{if(!valid(s))return;if(e!=null)failed(s,e);else{s.categories=categories;post(s,null);}});
    }
    private void page(Session s,int page){s.page=Math.max(0,page);s.history=null;module.finish(module.bridge.page(s.player.uuid(),s.category,s.page),(saves,e)->{if(!valid(s))return;if(e!=null)failed(s,e);else{s.saves=saves;if(saves.rows().isEmpty()){s.backup=null;s.items=null;post(s,null);}else load(s,saves.rows().getFirst().id());}});}
    private void load(Session s,int id){
        s.container="";s.selected="";s.excluded.clear();s.itemPage=0;s.backup=null;s.items=null;s.history=null;s.safety=false;
        module.finish(module.bridge.load(s.player.uuid(),id),(loaded,e)->{if(!valid(s))return;
            if(e!=null){module.warn("AXIR backup #"+id+" could not be loaded",e);s.notice="Backup preview unavailable. Select a save to retry.";post(s,null);return;}
            try{s.items=AxirItems.playerSnapshot(loaded.items());s.backup=loaded.backup();}catch(Exception invalid){failed(s,invalid);return;}
            post(s,null);
        });
    }
    @Override public void onButtonClick(ButtonClickEvent event){handle(event,List.of());}
    @Override public void onSelectionMenu(SelectionMenuEvent event){handle(event,event.getValues());}
    private void handle(GenericComponentInteractionCreateEvent event,List<String> values){
        String id=event.getComponentId();if(!id.startsWith("ax:")&&!id.startsWith("axc:"))return;
        boolean confirm=id.startsWith("axc:")||id.endsWith(":refund")||id.endsWith(":replace")||id.endsWith(":cancel")||id.endsWith(":delivered");
        if(confirm)event.deferReply(true).queue(hook->module.main(()->dispatch(event,values,hook)),ignored->{});
        else event.deferEdit().queue(hook->module.main(()->dispatch(event,values,hook)),ignored->{});
    }
    private void dispatch(GenericComponentInteractionCreateEvent event,List<String> values,InteractionHook hook){
        if(closed||event.getGuild()==null||!event.getGuild().getId().equals(module.config.guild())){privateError(hook,"This browser is unavailable.");return;}
        String[] parts=event.getComponentId().split(":");String actor=event.getUser().getId();
        if(!rate(actor)){privateError(hook,"Please wait a moment.");return;}
        if(parts[0].equals("axc")){if(parts.length==3)confirm(parts[1],parts[2],actor,hook);return;}
        if(parts.length!=4)return;Session s=sessions.get(parts[1]);
        if(s==null||!valid(s)||!s.channel.equals(event.getChannel().getId())||!s.message.equals(event.getMessageId())||!parts[2].equals(""+s.version)){privateError(hook,"This view changed or expired. Use the latest controls.");return;}
        if(s.busy){privateError(hook,"This view is updating.");return;}s.busy=true;
        authorize(actor,allowed->{
            if(!valid(s))return;if(!allowed){s.busy=false;privateError(hook,"You are not allowed to use AXIR.");return;}
            s.expires=System.currentTimeMillis()+module.config.sessionSeconds()*1000L;s.version++;
            try{act(s,parts[3],values,actor,hook);}catch(Exception e){s.busy=false;privateError(hook,"That action is unavailable. Refresh the browser.");post(s,null);}
        });
    }
    private void act(Session s,String action,List<String> values,String actor,InteractionHook hook){
        if(s.safety&&Set.of("exclude","refund","replace").contains(action))throw new IllegalArgumentException("Read-only safety copy");
        String value=values.isEmpty()?"":values.getFirst();
        switch(action){
            case "category"->{List<String> keys=categoryKeys(s);int index=Integer.parseInt(value);if(index<0||index>=keys.size())throw new IllegalArgumentException();s.category=keys.get(index);s.notice="";page(s,0);}
            case "catprev","catnext"->{s.categoryPage=Math.max(0,s.categoryPage+(action.equals("catnext")?1:-1));post(s,null);}
            case "categories"->categories(s);
            case "save"->{if(s.saves==null||s.saves.rows().stream().noneMatch(b->(""+b.id()).equals(value)))throw new IllegalArgumentException();s.notice="";load(s,Integer.parseInt(value));}
            case "newer","older"->{if(s.saves==null)throw new IllegalArgumentException();List<AxirBridge.Backup> rows=s.saves.rows();int index=0;for(int i=0;i<rows.size();i++)if(s.backup!=null&&rows.get(i).id()==s.backup.id())index=i;int next=index+(action.equals("older")?1:-1);if(next>=rows.size())page(s,s.page+1);else if(next<0){if(s.page>0)pageLast(s,s.page-1);else post(s,null);}else load(s,rows.get(next).id());}
            case "item"->{if(AxirItems.views(s.items,s.container,s.excluded).stream().noneMatch(i->i.path().equals(value)))throw new IllegalArgumentException();s.selected=value;post(s,null);}
            case "itemprev","itemnext"->{s.itemPage=Math.max(0,s.itemPage+(action.equals("itemnext")?1:-1));post(s,null);}
            case "open"->{AxirItems.View item=selected(s);if(item==null||item.children()<0)throw new IllegalArgumentException();s.container=item.path();s.selected="";s.itemPage=0;post(s,null);}
            case "back"->{int slash=s.container.lastIndexOf('/');s.container=slash<0?"":s.container.substring(0,slash);s.selected="";s.itemPage=0;post(s,null);}
            case "exclude"->{AxirItems.View item=selected(s);if(item==null||item.excluded()&&!s.excluded.contains(item.path()))throw new IllegalArgumentException();if(!s.excluded.remove(item.path())){s.excluded.removeIf(p->p.startsWith(item.path()+"/"));s.excluded.add(item.path());}post(s,null);}
            case "refund","replace"->refund(s,action.equals("replace")?"replace":"shulkers",actor,hook);
            case "history"->{s.history=List.of();module.finish(module.store.history(s.player.uuid()),(jobs,e)->{if(!valid(s))return;if(e!=null)failed(s,e);else{s.history=jobs;s.job=jobs.isEmpty()?"":jobs.getFirst().id();post(s,null);}});}
            case "job"->{if(s.history==null||s.history.stream().noneMatch(j->j.id().equals(value)))throw new IllegalArgumentException();s.job=value;post(s,null);}
            case "safety"->{AxirStore.Job job=job(s);if(job==null)throw new IllegalArgumentException();module.finish(module.store.safety(job.id(),s.player.uuid()),(bytes,e)->{if(!valid(s))return;if(e!=null||bytes==null){privateError(hook,"No safety copy is available. It may have expired under audit retention or delivery never reached preparation.");post(s,null);return;}try{s.items=AxirItems.decode(bytes,module.config.maxBytes());s.safety=true;s.history=null;s.saves=null;s.category="SAFETY_COPY";s.container="";s.selected="";s.excluded.clear();s.itemPage=0;s.backup=new AxirBridge.Backup(job.backup(),s.player.uuid(),s.player.name(),"SAFETY_COPY",job.created(),"Pre-refund inventory for request "+job.id().substring(0,8),"Not recorded",0);s.notice="Read-only safety copy • request "+job.id().substring(0,8);post(s,null);}catch(Exception invalid){failed(s,invalid);}});}
            case "retry"->{AxirStore.Job job=job(s);if(job==null)throw new IllegalArgumentException();module.finish(module.store.resolve(job.id(),"retry"),(changed,e)->{s.busy=false;module.refresh();if(e!=null||!Boolean.TRUE.equals(changed))privateError(hook,"This request cannot be retried. Held deliveries need manual review.");act(s,"history",List.of(),actor,hook);});}
            case "cancel","delivered"->{AxirStore.Job job=job(s);if(job==null)throw new IllegalArgumentException();Confirm c=new Confirm(token(),actor,s.id,s.version,s.channel,s.player.uuid(),s.player.name(),job.backup(),"",null,0,"",job.id(),action,System.currentTimeMillis()+60000);remember(c);confirmation(hook,c,"Resolve refund `"+job.id().substring(0,8)+"`?",action.equals("delivered")?"Mark delivered only after inspecting the player's inventory. No items will be granted.":(job.state().equals("REVIEW")?"**Confirm that this refund was NOT delivered**, after inspecting the inventory and journal safety copy. This does not remove any items. If it was delivered, cancel this confirmation and choose Mark delivered instead.":"Cancel the queued request. No items will be granted."));post(s,null);}
            default->throw new IllegalArgumentException();
        }
    }
    private void pageLast(Session s,int page){s.page=page;module.finish(module.bridge.page(s.player.uuid(),s.category,page),(saves,e)->{if(!valid(s))return;if(e!=null)failed(s,e);else{s.saves=saves;if(saves.rows().isEmpty())post(s,null);else load(s,saves.rows().getLast().id());}});}
    private AxirItems.View selected(Session s){return s.items==null?null:AxirItems.views(s.items,s.container,s.excluded).stream().filter(i->i.path().equals(s.selected)).findFirst().orElse(null);}
    private AxirStore.Job job(Session s){return s.history==null?null:s.history.stream().filter(j->j.id().equals(s.job)).findFirst().orElse(null);}
    private void refund(Session s,String mode,String actor,InteractionHook hook){
        if(s.items==null||s.backup==null)throw new IllegalArgumentException();ItemStack[] payload=AxirItems.filtered(s.items,s.excluded);
        if(Arrays.stream(payload).allMatch(AxirItems::empty)){s.busy=false;error(hook,"All items are excluded.");post(s,null);return;}
        if(mode.equals("shulkers")&&AxirItems.shulkers(payload).length>36){s.busy=false;error(hook,"Too many shulker boxes for one inventory. Exclude some boxes or use Replace inventory.");post(s,null);return;}
        byte[] frozen=AxirItems.encode(payload,module.config.maxBytes());int id=s.backup.id();
        module.finish(module.store.proof(s.player.uuid(),id),(proof,e)->{if(!valid(s))return;s.busy=false;if(e!=null){error(hook,"Refund history unavailable.");return;}
            Confirm c=new Confirm(token(),actor,s.id,s.version,s.channel,s.player.uuid(),s.player.name(),id,mode,frozen,proof.count(),proof.latest(),"","",System.currentTimeMillis()+60000);remember(c);
            String body=(mode.equals("replace")?"**Replaces storage, hotbar, armor and offhand. Excluded slots become empty.**":"Delivers included items in shulker boxes. Current inventory is preserved; insufficient space queues delivery.")+"\nEnder Chest is untouched. Offline or busy players receive a queued refund.";
            if(proof.count()>0)body="⚠ **This backup was already refunded "+proof.count()+" time(s). Confirming grants it again.**\nPrevious delivered request: `"+proof.latest().substring(0,8)+"`\n\n"+body;
            confirmation(hook,c,"Refund #"+id+" to "+safe(s.player.name())+"?",body);post(s,null);
        });
    }
    private void remember(Confirm c){confirmations.entrySet().removeIf(e->e.getValue().session().equals(c.session())&&e.getValue().owner().equals(c.owner()));if(confirmations.size()>=40)confirmations.clear();confirmations.put(c.id(),c);}
    private void confirmation(InteractionHook hook,Confirm c,String title,String text){hook.editOriginalEmbeds(new EmbedBuilder().setColor(Color.ORANGE).setTitle(title).setDescription(text).setFooter("Private confirmation • expires in 60 seconds").build()).setActionRow(Button.danger("axc:"+c.id()+":yes",c.repeats()>0?"Confirm repeat refund":"Confirm"),Button.secondary("axc:"+c.id()+":no","Cancel")).queue(null,ignored->{});}
    private void confirm(String id,String choice,String actor,InteractionHook hook){
        Confirm c=confirmations.get(id);if(c==null||!c.owner().equals(actor)||c.expires()<System.currentTimeMillis()){error(hook,"Confirmation expired.");return;}
        if(choice.equals("no")){confirmations.remove(id);error(hook,"Cancelled.");return;}
        Session s=sessions.get(c.session());if(s==null||!valid(s)||s.version!=c.version()){confirmations.remove(id);error(hook,"The browser changed. Review and confirm again.");return;}
        // Consume before async authorization; double-clicks cannot create a second request.
        confirmations.remove(id);
        authorize(actor,allowed->{if(!allowed){error(hook,"Permission denied.");return;}
            if(!valid(s)||s.version!=c.version()||!module.active()){error(hook,"The browser changed. Try again.");return;}
            if(!c.job().isEmpty()){module.finish(module.store.resolve(c.job(),c.action()),(changed,e)->{module.refresh();error(hook,e==null&&Boolean.TRUE.equals(changed)?"Request resolved.":"Request changed or could not be resolved.");});return;}
            module.finish(module.store.create(c.id(),c.player(),c.name(),c.backup(),c.mode(),actor,c.channel(),c.payload(),c.repeats(),c.previous(),module.config.maxPending(),module.config.perPlayer()),(job,e)->{module.refresh();error(hook,e==null?"Refund queued — `"+c.id().substring(0,8)+"`. Delivery updates will appear in this channel.":"Could not queue refund. It may already be pending or the queue is full.");});
        });
    }
    private void failed(Session s,Throwable e){module.warn("AXIR browser operation failed",e);s.busy=false;s.notice="Preview unavailable. Return to Categories to retry.";post(s,null);}
    private void post(Session s,byte[] ignored){
        if(!valid(s))return;s.busy=true;
        if(s.items==null||s.backup==null||s.history!=null){publish(s,embed(s,false),rows(s),null);return;}
        List<AxirItems.View> items=AxirItems.views(s.items,s.container,s.excluded);
        String key=s.player.uuid()+":"+s.backup.id()+":"+(s.safety?s.job:"")+":"+s.container+":"+new TreeSet<>(s.excluded)+":"+s.skin;
        AxirRenderer.Scene scene=new AxirRenderer.Scene(key,s.player.name(),""+s.backup.id(),AxirItems.title(s.backup.category()),DATE.format(Instant.ofEpochMilli(s.backup.time()))+" UTC",s.skin,s.container,items);
        module.finish(module.renderer.render(scene),(png,e)->{if(!valid(s))return;if(e!=null){s.notice="Saved inventory loaded. Image unavailable; use selectors or retry the save preview.";publish(s,embed(s,false),rows(s),null);}else publish(s,embed(s,true),rows(s),png);});
    }
    private void publish(Session s,MessageEmbed embed,List<ActionRow> rows,byte[] png){
        TextChannel channel=jda==null?null:jda.getTextChannelById(s.channel);if(channel==null){s.busy=false;return;}
        Consumer<Message> done=message->module.main(()->{if(valid(s)){s.message=message.getId();s.busy=false;}});
        Consumer<Throwable> fail=e->module.main(()->{s.busy=false;module.warn("AXIR Discord preview could not be updated",e);});
        try{if(s.message.isEmpty()){
            var action=s.initial.editOriginalEmbeds(embed).setContent("").setActionRows(rows).retainFilesById(List.of());if(png!=null)action.addFile(png,"inventory.png");action.queue(done,fail);
        }else{
            editPreview(channel,s.message,embed,rows,png).queue(done,fail);
        }}catch(RuntimeException error){fail.accept(error);}
    }
    static MessageAction editPreview(TextChannel channel,String message,MessageEmbed embed,List<ActionRow> rows,byte[] png){
        // JDA validates the initial edit payload immediately: an empty text edit throws before setEmbeds.
        MessageAction action=channel.editMessageEmbedsById(message,embed).setActionRows(rows).allowedMentions(List.of()).retainFilesById(List.of());
        if(png!=null)action.addFile(png,"inventory.png");return action;
    }
    private static Throwable rootCause(Throwable error){while((error instanceof CompletionException||error instanceof java.lang.reflect.InvocationTargetException)&&error.getCause()!=null)error=error.getCause();return error;}
    private MessageEmbed embed(Session s,boolean image){
        EmbedBuilder e=new EmbedBuilder().setColor(new Color(83,220,232)).setTitle(safe(s.player.name())+" • Inventory Restore").setFooter("StrafeMC - UTC Time");
        if(!s.notice.isEmpty())e.setDescription(safe(s.notice));
        if(s.history!=null){e.addField("Refund history","Latest "+s.history.size()+" requests. Select one to inspect or resolve.",false);AxirStore.Job job=job(s);if(job!=null)e.addField("Request "+job.id().substring(0,8),"Backup #"+job.backup()+" • "+safe(job.mode())+"\n**"+safe(job.state())+"** — "+safe(job.detail()),false);return e.build();}
        if(s.category.isEmpty()){e.setDescription("Browse Saves");return e.build();}
        if(s.backup==null){e.addField(AxirItems.title(s.category),"No preview loaded. Select a save below or return to Categories.",false);return e.build();}
        var b=s.backup;
        int index=1;if(s.saves!=null)for(int n=0;n<s.saves.rows().size();n++)if(s.saves.rows().get(n).id()==b.id())index=s.page*25+n+1;
        e.addField("Backup #"+b.id(),(s.saves==null?"":"Save "+index+" of "+s.saves.total()+" • ")+AxirItems.title(b.category())+"\n<t:"+(b.time()/1000)+":f>",true);
        e.addField("World",safe(b.world()==null?"Unknown":b.world())+"\nCoordinates hidden",true);
        String cause=backupDetail(b);
        e.addField(b.category().equals("DEATH")?"Cause of Death":"Save details",safe(cause),false);
        if(!s.container.isEmpty())e.addField("Container",safe(AxirItems.label(s.items,s.container))+" › Shulker contents",false);
        if(image)e.setImage("attachment://inventory.png");
        AxirItems.View item=selected(s);
        if(item==null)e.addField("Item information","Select an item below to inspect it or open a shulker box.",false);
        else{
            String detail="**"+safe(item.name())+"**\n"+safe(AxirItems.label(s.items,item.path()))+"\n"+safe(item.material())+" × "+item.amount()+" • **"+(item.excluded()?"Excluded":"Included")+"**";
            if(!item.durability().isEmpty())detail+="\nDurability: "+item.durability();
            if(item.children()>=0)detail+="\nShulker contents: "+item.children()+" occupied slots";
            if(!item.enchants().isEmpty())detail+="\n"+safe(String.join(" • ",item.enchants()));
            e.addField("Item information",AxirItems.clip(detail,1024),false);
            if(!item.lore().isEmpty())e.addField("Description",safe(String.join("\n",item.lore())),false);
        }
        e.addField("Refund scope",s.excluded.size()+" exclusion(s). Whole backup minus exclusions. Ender Chest stays untouched.",false);
        return e.build();
    }
    private List<ActionRow> rows(Session s){
        List<ActionRow> rows=new ArrayList<>();
        if(s.history!=null){
            if(!s.history.isEmpty()){var menu=SelectionMenu.create(id(s,"job")).setPlaceholder("Select a refund request");for(AxirStore.Job job:s.history)menu.addOption("#"+job.backup()+" • "+job.state()+" • "+job.id().substring(0,8),job.id());rows.add(ActionRow.of(menu.build()));}
            AxirStore.Job job=job(s);boolean terminal=job==null||Set.of("DONE","CANCELLED","APPLYING").contains(job.state());
            rows.add(ActionRow.of(Button.secondary(id(s,"history"),"Refresh"),Button.secondary(id(s,"categories"),"Categories")));
            rows.add(ActionRow.of(Button.primary(id(s,"retry"),"Retry").withDisabled(terminal||job.state().equals("REVIEW")),Button.danger(id(s,"cancel"),"Cancel request").withDisabled(terminal),Button.success(id(s,"delivered"),"Mark delivered").withDisabled(job==null||!job.state().equals("REVIEW"))));
            rows.add(ActionRow.of(Button.secondary(id(s,"safety"),"View safety copy").withDisabled(job==null)));
            return rows;
        }
        if(s.category.isEmpty()){
            List<String> keys=categoryKeys(s);
            int pages=Math.max(1,(keys.size()+24)/25);s.categoryPage=Math.min(s.categoryPage,pages-1);
            if(!keys.isEmpty()){var menu=SelectionMenu.create(id(s,"category")).setPlaceholder("Choose a save category");for(int n=s.categoryPage*25;n<Math.min(keys.size(),(s.categoryPage+1)*25);n++){String key=keys.get(n);menu.addOption(AxirItems.clip(AxirItems.title(key)+" ("+s.categories.get(key)+")",100),""+n);}rows.add(ActionRow.of(menu.build()));}
            rows.add(ActionRow.of(Button.secondary(id(s,"catprev"),"Previous categories").withDisabled(s.categoryPage==0),Button.secondary(id(s,"catnext"),"More categories").withDisabled(s.categoryPage+1>=pages),Button.secondary(id(s,"history"),"Refund history")));
            return rows;
        }
        if(s.saves!=null&&!s.saves.rows().isEmpty()){
            var saves=SelectionMenu.create(id(s,"save")).setPlaceholder("Select a saved inventory");
            for(var b:s.saves.rows())saves.addOptions(saveOption(b).withDefault(s.backup!=null&&s.backup.id()==b.id()));
            rows.add(ActionRow.of(saves.build()));
        }
        List<AxirItems.View> items=s.items==null?List.of():AxirItems.views(s.items,s.container,s.excluded);
        int itemPages=Math.max(1,(items.size()+24)/25);s.itemPage=Math.min(s.itemPage,itemPages-1);
        if(!items.isEmpty()){
            var menu=SelectionMenu.create(id(s,"item")).setPlaceholder("Inspect an item • page "+(s.itemPage+1));
            for(var item:items.subList(s.itemPage*25,Math.min(items.size(),(s.itemPage+1)*25)))menu.addOption(AxirItems.clip((item.excluded()?"✕ ":"")+item.name()+" × "+item.amount()+" • "+AxirItems.label(s.items,item.path()),100),item.path());rows.add(ActionRow.of(menu.build()));
        }
        int index=0;if(s.saves!=null&&s.backup!=null)for(int n=0;n<s.saves.rows().size();n++)if(s.saves.rows().get(n).id()==s.backup.id())index=s.page*25+n;
        List<Button> navigation=new ArrayList<>(List.of(Button.secondary(id(s,"newer"),"Newer").withDisabled(s.saves==null||index==0),Button.secondary(id(s,"older"),"Older").withDisabled(s.saves==null||index+1>=s.saves.total()),Button.secondary(id(s,"categories"),"Categories")));
        if(itemPages>1){navigation.add(Button.secondary(id(s,"itemprev"),"◀ Items").withDisabled(s.itemPage==0));navigation.add(Button.secondary(id(s,"itemnext"),"Items ▶").withDisabled(s.itemPage+1>=itemPages));}rows.add(ActionRow.of(navigation));
        AxirItems.View selected=selected(s);
        boolean inherited=selected!=null&&selected.excluded()&&!s.excluded.contains(selected.path());
        rows.add(ActionRow.of(Button.primary(id(s,"open"),"Open shulker").withDisabled(selected==null||selected.children()<0),Button.secondary(id(s,"back"),"Back to parent").withDisabled(s.container.isEmpty()),Button.secondary(id(s,"exclude"),inherited?"Parent excluded":selected!=null&&s.excluded.contains(selected.path())?"Include item":"Exclude item").withDisabled(s.safety||selected==null||inherited)));
        boolean none=s.safety||s.items==null||!AxirItems.hasIncluded(s.items,s.excluded);
        rows.add(ActionRow.of(Button.success(id(s,"refund"),"Refund shulkers").withDisabled(none),Button.danger(id(s,"replace"),"Replace inventory").withDisabled(none),Button.secondary(id(s,"history"),"Refund history")));
        return rows;
    }
    private String id(Session s,String action){return "ax:"+s.id+":"+s.version+":"+action;}
    private List<String> categoryKeys(Session s){List<String> keys=new ArrayList<>(s.categories.keySet());keys.sort(Comparator.comparing((String k)->!k.equals("ALL")).thenComparing(k->k));return keys;}
    /** Keep identifying metadata and time visible even when a recorded reason is very long. */
    static SelectOption saveOption(AxirBridge.Backup backup){
        String category=AxirItems.clip(optionText(AxirItems.title(backup.category())),24);
        String prefix="#"+backup.id()+" • "+category+": ";
        String suffix=" • "+DATE.format(Instant.ofEpochMilli(backup.time()))+" UTC";
        String detail=optionText(backupDetail(backup));
        String label=prefix+AxirItems.clip(detail,100-prefix.length()-suffix.length())+suffix;
        String description=switch(backup.category()){
            case "DEATH"->"Cause of Death: ";case "WORLD_CHANGE"->"Worlds: ";
            case "GAMEMODE_CHANGE"->"Game modes: ";case "CONTAINER_CLOSE"->"Container: ";default->"Details: ";
        };
        return SelectOption.of(label,""+backup.id()).withDescription(AxirItems.clip(description+detail,100));
    }
    static String backupDetail(AxirBridge.Backup backup){
        String cause=backup.cause();
        if(cause==null||cause.isBlank()){
            if(Set.of("JOIN","QUIT").contains(backup.category())&&backup.world()!=null&&!backup.world().isBlank())return "World: "+backup.world();
            return Set.of("WORLD_CHANGE","GAMEMODE_CHANGE").contains(backup.category())?"Transition not recorded":"Not recorded";
        }
        if(cause.startsWith("StrafeDiscord:"))return "Saved by Discord staff";
        if(backup.category().equals("WORLD_CHANGE"))return cause.replace(" -> "," → ");
        if(backup.category().equals("GAMEMODE_CHANGE")){
            String[] modes=cause.split(" -> ",2);
            if(modes.length==2)return AxirItems.title(modes[0])+" → "+AxirItems.title(modes[1]);
        }
        return recordedCause(cause);
    }
    private static String optionText(String text){return text.replaceAll("\\p{Cntrl}"," ").replace('@','＠').trim();}
    private static String recordedCause(String text){int split=text.indexOf(" (");String reason=split<0?text:text.substring(0,split);return (reason.matches("[A-Z_]+")?AxirItems.title(reason):reason)+(split<0?"":text.substring(split));}
    private static String token(){return UUID.randomUUID().toString().replace("-","");}
    private static String safe(String value){return AxirItems.clip(value==null?"":value.replace("@","＠").replace("`","ˋ").replace("*","∗").replace("_","＿"),1000);}
    private void error(InteractionHook hook,String text){saving.remove(hook);hook.editOriginal(text).queue(null,ignored->{});}
    private void privateError(InteractionHook hook,String text){hook.sendMessage(text).setEphemeral(true).allowedMentions(List.of()).queue(null,ignored->{});}
    void tick(){
        if(closed)return;attach();ticks++;long now=System.currentTimeMillis();
        sessions.values().removeIf(s->s.expires<now);confirmations.values().removeIf(c->c.expires()<now);
        if(ticks%10!=0||flushing||!connected())return;flushing=true;
        module.finish(module.store.notices(),(notices,e)->{flushing=false;if(e!=null||closed||!connected())return;for(AxirStore.Notice notice:notices){if(!sending.add(notice.id()))continue;TextChannel channel=jda.getTextChannelById(notice.channel());if(channel==null||!channel.getGuild().getId().equals(module.config.guild())){failedNotice(notice.id());continue;}
            channel.sendMessage("<@"+notice.actor()+"> "+notice.text()).allowedMentions(List.of()).mentionUsers(notice.actor()).queue(message->module.main(()->module.finish(module.store.sent(notice.id()),(v,err)->sending.remove(notice.id()))),err->module.main(()->failedNotice(notice.id())));
        }});
    }
    private void failedNotice(long id){module.finish(module.store.failedNotice(id),(v,e)->sending.remove(id));}
    @Override public void close(){if(closed)return;closed=true;for(InteractionHook hook:List.copyOf(saving))error(hook,"Preview interrupted. Use /axir view to check recent saves.");saving.clear();sessions.clear();confirmations.clear();rates.clear();if(jda!=null)jda.removeEventListener(this);
        if(registered){DiscordSRV.api.removeSlashCommandProvider(this);if(jda!=null&&jda==DiscordSRV.getPlugin().getJda()&&jda.getStatus()==JDA.Status.CONNECTED)DiscordSRV.api.updateSlashCommands();}jda=null;
    }
}
