package cerberooz.cerberooz.strafeSMPCore.axir;

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.block.ShulkerBox;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.Damageable;
import java.util.*;

/** Bukkit item access belongs on main. Renderers only receive immutable text/icon descriptors. */
final class AxirItems {
    record View(String path,String name,String material,int amount,String durability,List<String> enchants,List<String> lore,String icon,boolean excluded,int children) { }
    private static final PlainTextComponentSerializer TEXT=PlainTextComponentSerializer.plainText();
    static boolean empty(ItemStack i){return i==null||i.getType().isAir()||i.getAmount()<1;}
    static ItemStack[] copy(ItemStack[] source){return Arrays.stream(source).map(i->empty(i)?null:i.clone()).toArray(ItemStack[]::new);}
    static ItemStack[] playerSnapshot(ItemStack[] source){
        if(source==null||source.length!=41&&source.length!=43)throw new IllegalArgumentException("Unsupported inventory layout (expected 41 or 43 slots)");
        // 1.21.11 exposes BODY/SADDLE equipment after offhand. They are not in the approved
        // player-refund scope; only normalize empty reserved slots, never discard real items.
        for(int n=41;n<source.length;n++)if(!empty(source[n]))throw new IllegalArgumentException("Unsupported extra equipment contains an item; snapshot needs manual review");
        ItemStack[] items=copy(Arrays.copyOf(source,41));int[] count={0};validate(items,0,count);return items;
    }
    static ItemStack[] scopedContents(ItemStack[] live,ItemStack[] managed){
        if(live.length!=41&&live.length!=43||managed.length!=41)throw new IllegalArgumentException("Unsupported inventory layout");
        ItemStack[] result=copy(live);System.arraycopy(copy(managed),0,result,0,41);return result;
    }
    private static void validate(ItemStack[] items,int depth,int[] count){
        if(depth>3)throw new IllegalArgumentException("Container nesting exceeds 3 levels");
        for(ItemStack item:items)if(!empty(item)){if(++count[0]>2048)throw new IllegalArgumentException("Inventory contains too many items");ItemStack[] inner=children(item);if(inner!=null)validate(inner,depth+1,count);}
    }
    static ItemStack[] children(ItemStack item){
        if(!empty(item)&&item.getItemMeta() instanceof BlockStateMeta meta&&meta.getBlockState() instanceof ShulkerBox box)return copy(box.getInventory().getContents());return null;
    }
    static ItemStack[] at(ItemStack[] root,String container){
        ItemStack[] items=root;if(container.isEmpty())return items;
        for(String segment:container.split("/")){int slot=Integer.parseInt(segment);if(slot<0||slot>=items.length||empty(items[slot]))throw new IllegalArgumentException("Item no longer exists");items=children(items[slot]);if(items==null)throw new IllegalArgumentException("Not a shulker box");}return items;
    }
    static boolean excluded(Set<String> exclusions,String path){for(String p=path;!p.isEmpty();){if(exclusions.contains(p))return true;int i=p.lastIndexOf('/');if(i<0)break;p=p.substring(0,i);}return false;}
    static String path(String parent,int slot){return parent.isEmpty()?""+slot:parent+"/"+slot;}
    static boolean hasIncluded(ItemStack[] items,Set<String> exclusions){for(int n=0;n<items.length;n++)if(!empty(items[n])&&!exclusions.contains(""+n))return true;return false;}
    static String label(ItemStack[] root,String path){
        if(path.isEmpty())return "Inventory";StringBuilder out=new StringBuilder();ItemStack[] items=root;String[] segments=path.split("/");
        for(int n=0;n<segments.length;n++){int slot=Integer.parseInt(segments[n]);if(n==0)out.append(slot<9?"Hotbar "+(slot+1):slot<36?"Inventory "+(slot-8):switch(slot){case 36->"Boots";case 37->"Leggings";case 38->"Chestplate";case 39->"Helmet";default->"Offhand";});else out.append(" › Slot ").append(slot+1);
            if(n+1<segments.length){ItemStack parent=items[slot];out.append(" • ").append(parent.getItemMeta().hasDisplayName()?TEXT.serialize(parent.getItemMeta().displayName()):title(parent.getType().name()));items=children(parent);}
        }return clip(out.toString(),300);
    }
    static ItemStack[] filtered(ItemStack[] root,Set<String> exclusions){return filtered(root,exclusions,"");}
    private static ItemStack[] filtered(ItemStack[] source,Set<String> exclusions,String parent){
        ItemStack[] result=copy(source);for(int n=0;n<result.length;n++){
            String p=path(parent,n);if(excluded(exclusions,p)){result[n]=null;continue;}
            ItemStack[] inner=children(result[n]);if(inner!=null){BlockStateMeta meta=(BlockStateMeta)result[n].getItemMeta();ShulkerBox box=(ShulkerBox)meta.getBlockState();box.getInventory().setContents(filtered(inner,exclusions,p));meta.setBlockState(box);result[n].setItemMeta(meta);}
        }return result;
    }
    static List<View> views(ItemStack[] root,String parent,Set<String> exclusions){
        List<View> views=new ArrayList<>();ItemStack[] items=at(root,parent);
        for(int slot=0;slot<items.length;slot++)if(!empty(items[slot])){
            ItemStack item=items[slot];var meta=item.getItemMeta();String material=title(item.getType().name());String name=meta.hasDisplayName()?TEXT.serialize(meta.displayName()):material;
            List<String> enchants=item.getEnchantments().entrySet().stream().map(e->title(e.getKey().getKey().getKey())+" "+e.getValue()).sorted().toList();
            List<String> lore=meta.lore()==null?List.of():meta.lore().stream().map(TEXT::serialize).limit(12).toList();
            String durability=meta instanceof Damageable d&&item.getType().getMaxDurability()>0?(item.getType().getMaxDurability()-d.getDamage())+" / "+item.getType().getMaxDurability():"";
            String icon=item.getType().name().toLowerCase(Locale.ROOT);String custom=meta.getPersistentDataContainer().get(new org.bukkit.NamespacedKey("strafesmpcore","custom_item_id"),org.bukkit.persistence.PersistentDataType.STRING);
            if(custom!=null&&custom.matches("[a-z0-9_]{1,80}"))icon=custom;else if(meta.hasItemModel())icon=meta.getItemModel().toString().replace(':','_');
            String p=path(parent,slot);ItemStack[] inner=children(item);views.add(new View(p,clip(name,120),material,item.getAmount(),durability,enchants,lore,icon,excluded(exclusions,p),inner==null?-1:(int)Arrays.stream(inner).filter(i->!empty(i)).count()));
        }return List.copyOf(views);
    }
    static ItemStack[] shulkers(ItemStack[] source){
        List<ItemStack> output=new ArrayList<>(),loose=new ArrayList<>();for(ItemStack item:source)if(!empty(item)){if(children(item)!=null)output.add(item.clone());else loose.add(item.clone());}
        for(int start=0;start<loose.size();start+=27){ItemStack item=new ItemStack(Material.SHULKER_BOX);BlockStateMeta meta=(BlockStateMeta)item.getItemMeta();ShulkerBox box=(ShulkerBox)meta.getBlockState();for(int j=start;j<Math.min(start+27,loose.size());j++)box.getInventory().setItem(j-start,loose.get(j));meta.setBlockState(box);item.setItemMeta(meta);output.add(item);}return output.toArray(ItemStack[]::new);
    }
    /** Merge into storage only, preserving armor/offhand and refusing all overflow. */
    static ItemStack[] merge(ItemStack[] current,ItemStack[] additions){
        ItemStack[] result=copy(current);for(ItemStack source:additions){ItemStack left=source.clone();for(int n=0;n<36&&left.getAmount()>0;n++)if(!empty(result[n])&&result[n].isSimilar(left)){int add=Math.min(left.getAmount(),Math.max(0,result[n].getMaxStackSize()-result[n].getAmount()));result[n].setAmount(result[n].getAmount()+add);left.setAmount(left.getAmount()-add);}for(int n=0;n<36&&left.getAmount()>0;n++)if(empty(result[n])){int add=Math.min(left.getAmount(),left.getMaxStackSize());result[n]=left.clone();result[n].setAmount(add);left.setAmount(left.getAmount()-add);}if(left.getAmount()>0)return null;}return result;
    }
    static byte[] encode(ItemStack[] items,int cap){byte[] bytes=ItemStack.serializeItemsAsBytes(Arrays.asList(items));if(bytes.length>cap)throw new IllegalArgumentException("Snapshot exceeds size limit");return bytes;}
    static ItemStack[] decode(byte[] bytes,int cap){if(bytes.length>cap)throw new IllegalArgumentException("Snapshot exceeds size limit");return playerSnapshot(ItemStack.deserializeItemsFromBytes(bytes));}
    static String title(String value){StringBuilder out=new StringBuilder();for(String word:value.toLowerCase(Locale.ROOT).split("[_ ]")){if(!out.isEmpty())out.append(' ');if(!word.isEmpty())out.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));}return out.toString();}
    static String clip(String text,int limit){return text==null?"":text.length()<=limit?text:text.substring(0,limit-1)+"…";}
}
