package cerberooz.cerberooz.strafeSMPCore.rtpq;

import cerberooz.cerberooz.strafeSMPCore.team.TeamTextInput;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.*;
import java.util.*;
import java.util.function.Consumer;

final class RtpqMenus implements Listener,AutoCloseable {
    private final RtpqModule module;
    private final TeamTextInput input;
    private final Map<UUID,String> viewing=new HashMap<>();
    private static final class Menu implements InventoryHolder {
        final UUID viewer;final Map<Integer,Runnable> actions=new HashMap<>();Inventory inventory;
        Menu(UUID viewer){this.viewer=viewer;}public Inventory getInventory(){return inventory;}
    }
    RtpqMenus(RtpqModule module){this.module=module;input=new TeamTextInput(module.plugin());Bukkit.getPluginManager().registerEvents(this,module.plugin());}
    private Menu menu(Player p,int size,String title){Menu m=new Menu(p.getUniqueId());m.inventory=Bukkit.createInventory(m,size,Component.text(title,NamedTextColor.DARK_AQUA));return m;}
    private static ItemStack icon(Material material,String title,String... lore){ItemStack item=new ItemStack(material);var meta=item.getItemMeta();meta.displayName(Component.text(title,NamedTextColor.AQUA).decoration(TextDecoration.ITALIC,false));meta.lore(Arrays.stream(lore).map(s->Component.text(s,NamedTextColor.GRAY).decoration(TextDecoration.ITALIC,false)).toList());item.setItemMeta(meta);return item;}
    private void put(Menu m,int slot,Material material,String name,Runnable action,String... lore){m.inventory.setItem(slot,icon(material,name,lore));if(action!=null)m.actions.put(slot,action);}
    private void show(Player p,Menu m,String id){viewing.put(p.getUniqueId(),id);p.openInventory(m.inventory);}
    void list(Player player,int page){Menu m=menu(player,54,"RTPQ Zones");List<RtpqZone> zones=List.copyOf(module.zones.values());for(int i=page*45;i<Math.min(zones.size(),page*45+45);i++){var z=zones.get(i);put(m,i-page*45,Material.END_PORTAL_FRAME,z.id(),()->zone(player,z.id()),z.ready()?"Active":"Finish zone setup",z.targets().size()+" destination world(s)");}put(m,49,Material.EMERALD,"Create Zone",()->ask(player,"Zone ID","",value->{module.update(RtpqZone.fresh(value.toLowerCase(Locale.ROOT)));zone(player,value.toLowerCase(Locale.ROOT));},()->list(player,page)));if(page>0)put(m,45,Material.ARROW,"Previous",()->list(player,page-1));if(zones.size()>(page+1)*45)put(m,53,Material.ARROW,"Next",()->list(player,page+1));show(player,m,"");}
    void zone(Player player,String id){var z=module.require(id);Menu m=menu(player,45,"RTPQ · "+id);
        put(m,4,Material.BOOK,"Queue Status",null,"Queued: "+module.placeholder(player.getUniqueId(),"count_"+id),"Next cycle: "+module.placeholder(player.getUniqueId(),"countdown_"+id)+"s",z.ready()?"Ready":"Mark some zone blocks and add a destination");
        put(m,10,Material.LEVER,z.enabled()?"Enabled":"Disabled",()->{module.update(z.settings(!z.enabled(),z.interval(),z.effectSeconds(),z.effect()));zone(player,id);});
        put(m,12,RtpqModule.MARKER_MATERIAL,"Get Zone Blocks",()->{module.blocks(player,module.require(id));},"Each placed block marks its exact position","Build any shape, including different heights","Zone: "+z.area().count()+" block(s)","Solid markers; stand on them to queue");
        put(m,20,Material.SHEARS,"Remove Block Here",()->{module.removeBlock(id,module.pointAtFeet(id,player.getLocation()));zone(player,id);},"Remove the marked space at your feet","Or break a marker as admin");
        put(m,22,Material.SPONGE,"Clear Zone Shape",()->confirmClear(player,id),"Clear all marked spaces",z.area().hasLegacy()?"Includes the old corner selection":"Keep destinations and all other settings");
        put(m,24,z.markersVisible()?Material.LIME_DYE:Material.GRAY_DYE,"Markers: "+(z.markersVisible()?"Shown":"Hidden"),()->{module.markerVisibility(id,!module.require(id).markersVisible());zone(player,id);},"Click to "+(z.markersVisible()?"hide":"show")+" placed marker blocks","Queue stays active while markers are hidden","Occupied spaces appear when clear");
        put(m,14,Material.CLOCK,"Cycle Interval",()->ask(player,"Seconds between cycles",Integer.toString(z.interval()),value->{module.update(module.require(id).settings(z.enabled(),Integer.parseInt(value),z.effectSeconds(),z.effect()));zone(player,id);},()->zone(player,id)),z.interval()+" seconds","Runs continuously, including when empty");
        put(m,16,Material.ENDER_PEARL,"Destination Worlds",()->targets(player,id),z.targets().size()+" world(s)","World, coordinate bounds, and regions");
        put(m,29,Material.ENDER_EYE,"Animation Shape",()->effects(player,id),title(z.effect().shape().name()),"One animation spanning the whole zone");
        put(m,30,Material.FIREWORK_STAR,"Particle Type",()->particles(player,id,0),title(z.effect().particle().name()),"Combine any particle with any shape");
        put(m,31,Material.REPEATER,"Animation Duration",()->ask(player,"Animation seconds",Integer.toString(z.effectSeconds()),value->{var live=module.require(id);module.update(live.settings(live.enabled(),live.interval(),Integer.parseInt(value),live.effect()));zone(player,id);},()->zone(player,id)),z.effectSeconds()+" seconds");
        put(m,32,Material.REDSTONE,"Particle Settings",()->particleData(player,id),"Colors, size, block, item and timing");
        put(m,33,Material.TNT,"Delete Zone",()->confirmDelete(player,id),"Remove this RTPQ zone");put(m,40,Material.BARRIER,"Back",()->list(player,0));show(player,m,id);
    }
    private void targets(Player p,String id){var z=module.require(id);Menu m=menu(p,54,"RTPQ Destinations");for(int i=0;i<z.targets().size();i++){var t=z.targets().get(i);put(m,i,Material.GRASS_BLOCK,t.world(),()->target(p,id,t.world()),"X: "+t.minX()+" to "+t.maxX(),"Z: "+t.minZ()+" to "+t.maxZ(),"Allowed regions: "+(t.regions().isEmpty()?"Anywhere":String.join(", ",t.regions())),"Excluded: "+String.join(", ",t.excluded()));}put(m,49,Material.EMERALD,"Add World",()->worlds(p,id));put(m,53,Material.BARRIER,"Back",()->zone(p,id));show(p,m,"");}
    private void worlds(Player p,String id){Menu m=menu(p,54,"Choose RTP World");List<World> worlds=Bukkit.getWorlds();for(int i=0;i<Math.min(45,worlds.size());i++){World world=worlds.get(i);put(m,i,Material.GRASS_BLOCK,world.getName(),()->{var z=module.require(id);if(z.targets().stream().noneMatch(t->t.world().equals(world.getName()))){var list=new ArrayList<>(z.targets());list.add(new RtpqZone.Target(world.getName(),-5000,5000,-5000,5000,List.of(),List.of()));module.update(z.targets(list));}target(p,id,world.getName());});}put(m,49,Material.NAME_TAG,"Enter World Name",()->ask(p,"Destination world","world",value->{var z=module.require(id);var list=new ArrayList<>(z.targets());if(list.stream().anyMatch(t->t.world().equals(value)))throw new IllegalArgumentException("World already added.");list.add(new RtpqZone.Target(value,-5000,5000,-5000,5000,List.of(),List.of()));module.update(z.targets(list));target(p,id,value);},()->worlds(p,id)),"Also accepts unloaded world names");put(m,53,Material.BARRIER,"Back",()->targets(p,id));show(p,m,"");}
    private RtpqZone.Target find(String id,String world){return module.require(id).targets().stream().filter(t->t.world().equals(world)).findFirst().orElseThrow(()->new IllegalArgumentException("Destination was removed."));}
    private void change(String id,RtpqZone.Target next){var z=module.require(id);var list=new ArrayList<>(z.targets());for(int i=0;i<list.size();i++)if(list.get(i).world().equals(next.world())){list.set(i,next);module.update(z.targets(list));return;}throw new IllegalArgumentException("Destination was removed.");}
    private void target(Player p,String id,String world){var t=find(id,world);Menu m=menu(p,27,"RTPQ · "+world);
        put(m,10,Material.COMPASS,"Coordinate Bounds",()->ask(p,"minX maxX minZ maxZ",t.minX()+" "+t.maxX()+" "+t.minZ()+" "+t.maxZ(),value->{String[] v=value.trim().split("\\s+");if(v.length!=4)throw new IllegalArgumentException("Enter four numbers: minX maxX minZ maxZ");var live=find(id,world);change(id,new RtpqZone.Target(world,Integer.parseInt(v[0]),Integer.parseInt(v[1]),Integer.parseInt(v[2]),Integer.parseInt(v[3]),live.regions(),live.excluded()));target(p,id,world);},()->target(p,id,world)),"X: "+t.minX()+" to "+t.maxX(),"Z: "+t.minZ()+" to "+t.maxZ());
        put(m,12,Material.MAP,"Allowed Regions",()->ask(p,"Region names or none",t.regions().isEmpty()?"none":String.join(",",t.regions()),value->{var live=find(id,world);change(id,new RtpqZone.Target(world,live.minX(),live.maxX(),live.minZ(),live.maxZ(),RtpqModule.names(value),live.excluded()));target(p,id,world);},()->target(p,id,world)),t.regions().isEmpty()?"Anywhere within bounds":String.join(", ",t.regions()),"Comma-separated WorldGuard region IDs","none = no region restriction");
        put(m,14,Material.REDSTONE,"Excluded Regions",()->ask(p,"Excluded regions or none",t.excluded().isEmpty()?"none":String.join(",",t.excluded()),value->{var live=find(id,world);change(id,new RtpqZone.Target(world,live.minX(),live.maxX(),live.minZ(),live.maxZ(),live.regions(),RtpqModule.names(value)));target(p,id,world);},()->target(p,id,world)),t.excluded().isEmpty()?"None":String.join(", ",t.excluded()),"Exclusions always take priority");
        put(m,16,Material.TNT,"Remove Destination",()->{var z=module.require(id);module.update(z.targets(z.targets().stream().filter(a->!a.world().equals(world)).toList()));targets(p,id);});put(m,26,Material.BARRIER,"Back",()->targets(p,id));show(p,m,"");
    }
    private void effects(Player p,String id){
        Menu m=menu(p,27,"RTPQ Animation Shapes");Material[] icons={Material.CHERRY_SAPLING,Material.END_ROD,Material.SOUL_LANTERN,Material.BLAZE_POWDER,Material.ENDER_EYE,Material.LIGHTNING_ROD};int index=0;
        for(var shape:RtpqAnimation.Shape.values()){
            put(m,10+index,icons[index],title(shape.name()),()->{var z=module.require(id);module.update(z.settings(z.enabled(),z.interval(),z.effectSeconds(),z.effect().shape(shape)));zone(p,id);},"Uses your selected particle type","Spans the whole zone");index++;
        }
        put(m,26,Material.BARRIER,"Back",()->zone(p,id));show(p,m,"");
    }
    private void particles(Player p,String id,int page){
        Menu m=menu(p,54,"RTPQ Particles · "+(page+1));List<Particle> all=Arrays.stream(Particle.values()).sorted(Comparator.comparing(Enum::name)).toList();
        for(int i=page*45;i<Math.min(all.size(),page*45+45);i++){
            Particle particle=all.get(i);
            put(m,i-page*45,Material.FIREWORK_STAR,title(particle.name()),()->{var z=module.require(id);module.update(z.settings(z.enabled(),z.interval(),z.effectSeconds(),z.effect().particle(particle)));zone(p,id);},"Data: "+(particle.getDataType()==Void.class?"None":particle.getDataType().getSimpleName()),"Uses your selected animation shape");
        }
        if(page>0)put(m,45,Material.ARROW,"Previous",()->particles(p,id,page-1));
        put(m,49,Material.NAME_TAG,"Enter Particle Name",()->ask(p,"Particle name",module.require(id).effect().particle().name(),value->{var z=module.require(id);module.update(z.settings(z.enabled(),z.interval(),z.effectSeconds(),z.effect().particle(RtpqAnimation.parseParticle(value))));zone(p,id);},()->particles(p,id,page)));
        if(all.size()>(page+1)*45)put(m,50,Material.ARROW,"Next",()->particles(p,id,page+1));
        put(m,53,Material.BARRIER,"Back",()->zone(p,id));show(p,m,"");
    }
    private void particleData(Player p,String id){
        Menu m=menu(p,27,"RTPQ Particle Settings");var effect=module.require(id).effect();
        put(m,4,Material.BOOK,title(effect.particle().name()),null,"Only compatible settings affect this particle","Data: "+effect.particle().getDataType().getSimpleName());
        String[] keys={"color","end-color","size","block","item","power","duration","delay"};
        String[] labels={"Color (RRGGBB)","End Color (RRGGBB)","Size (0.01–4)","Block Data","Item Material","Power (0–4)","Travel Ticks (1–200)","Delay Ticks (0–200)"};
        Material[] icons={Material.RED_DYE,Material.CYAN_DYE,Material.SLIME_BALL,Material.CHERRY_LEAVES,Material.PINK_PETALS,Material.BLAZE_POWDER,Material.CLOCK,Material.REPEATER};
        for(int i=0;i<keys.length;i++){
            String key=keys[i],label=labels[i];
            put(m,10+i,icons[i],label,()->ask(p,label,module.require(id).effect().value(key),value->{var z=module.require(id);module.update(z.settings(z.enabled(),z.interval(),z.effectSeconds(),z.effect().data(key,value)));particleData(p,id);},()->particleData(p,id)),effect.value(key));
        }
        put(m,26,Material.BARRIER,"Back",()->zone(p,id));show(p,m,"");
    }
    private void confirmDelete(Player p,String id){Menu m=menu(p,27,"Delete RTPQ · "+id);put(m,11,Material.LIME_CONCRETE,"Confirm Delete",()->{module.delete(id);list(p,0);});put(m,15,Material.RED_CONCRETE,"Cancel",()->zone(p,id));show(p,m,"");}
    private void confirmClear(Player p,String id){Menu m=menu(p,27,"Clear Shape · "+id);put(m,11,Material.LIME_CONCRETE,"Confirm Clear Shape",()->{module.clearArea(id);zone(p,id);},"Keeps destinations, timing and particle settings");put(m,15,Material.RED_CONCRETE,"Cancel",()->zone(p,id));show(p,m,"");}
    private void ask(Player p,String title,String initial,Consumer<String> action,Runnable back){input.open(p,title,initial,value->{if(!RtpqModule.admin(p))return;try{action.accept(value);}catch(RuntimeException failure){RtpqModule.tell(p,failure.getMessage());back.run();}},back);}
    private static String title(String s){return s.charAt(0)+s.substring(1).toLowerCase(Locale.ROOT).replace('_',' ');}
    void refresh(){for(var e:new ArrayList<>(viewing.entrySet())){Player p=Bukkit.getPlayer(e.getKey());if(p==null||!(p.getOpenInventory().getTopInventory().getHolder() instanceof Menu)){viewing.remove(e.getKey());continue;}String id=e.getValue();if(!id.isBlank()&&module.zones.containsKey(id)){var m=(Menu)p.getOpenInventory().getTopInventory().getHolder();m.inventory.setItem(4,icon(Material.BOOK,"Queue Status","Queued: "+module.placeholder(e.getKey(),"count_"+id),"Next cycle: "+module.placeholder(e.getKey(),"countdown_"+id)+"s"));}}}
    @EventHandler(priority=EventPriority.HIGHEST) public void click(InventoryClickEvent e){if(!(e.getView().getTopInventory().getHolder() instanceof Menu m))return;e.setCancelled(true);if(!(e.getWhoClicked() instanceof Player p)||!m.viewer.equals(p.getUniqueId())||!RtpqModule.admin(p)||!e.isLeftClick()&&!e.isRightClick())return;Runnable action=m.actions.get(e.getRawSlot());if(action!=null)Bukkit.getScheduler().runTask(module.plugin(),()->{if(p.isOnline()&&RtpqModule.admin(p)&&p.getOpenInventory().getTopInventory()==m.inventory)try{action.run();}catch(RuntimeException failure){RtpqModule.tell(p,failure.getMessage());}});}
    @EventHandler(priority=EventPriority.HIGHEST) public void drag(InventoryDragEvent e){if(e.getView().getTopInventory().getHolder() instanceof Menu)e.setCancelled(true);}
    @Override public void close(){HandlerList.unregisterAll(this);viewing.clear();}
}
