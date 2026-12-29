package cerberooz.cerberooz.strafeSMPCore.team;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Only server-shop sale prices are modified. Vault services and arbitrary deposits are never wrapped. */
final class TeamSaleBoost implements Listener, AutoCloseable {
    private static final Set<String> SALES=Set.of("SELL_SCREEN","SELL_ALL_SCREEN","QUICK_SELL","SELL_GUI_SCREEN","SELL_ALL_COMMAND","AUTO_SELL_CHEST","API_SELL");
    private final JavaPlugin plugin;
    private final TeamBenefits benefits;
    private final Map<String,Hook> hooks=new ConcurrentHashMap<>();
    private record Hook(String source,Listener listener,AtomicBoolean failed) {}
    TeamSaleBoost(JavaPlugin plugin,TeamBenefits benefits){this.plugin=plugin;this.benefits=benefits;}
    void start() {
        Bukkit.getPluginManager().registerEvents(this,plugin);
        for(String name:List.of("EconomyShopGUI","EconomyShopGUI-Premium","AxSellwands","Essentials")) {
            Plugin target=Bukkit.getPluginManager().getPlugin(name);if(target!=null&&target.isEnabled())attach(target);
        }
    }
    @EventHandler public void enabled(PluginEnableEvent event){attach(event.getPlugin());}
    @EventHandler public void disabled(PluginDisableEvent event){Hook hook=hooks.remove(event.getPlugin().getName());if(hook!=null)HandlerList.unregisterAll(hook.listener());}
    boolean connected(){return hooks.values().stream().anyMatch(hook->!hook.failed().get()&&benefits.sellingEnabled(hook.source()));}
    private void attach(Plugin target) {
        String name=target.getName();boolean shop=name.equals("EconomyShopGUI")||name.equals("EconomyShopGUI-Premium");
        boolean essentials=name.equals("Essentials");
        if(!shop&&!name.equals("AxSellwands")&&!essentials||hooks.containsKey(name))return;
        Listener listener=new Listener(){};AtomicBoolean failed=new AtomicBoolean();
        try {
            Class<? extends Event> event=Class.forName(shop?"me.gypopo.economyshopgui.api.events.PreTransactionEvent":essentials?"net.ess3.api.events.UserBalanceUpdateEvent":"com.artillexstudios.axsellwands.api.events.AxSellwandsSellEvent",true,target.getClass().getClassLoader()).asSubclass(Event.class);
            SaleHandler handler=shop?shopHandler(event):essentials?essentialsHandler(event):wandHandler(event,target);
            String source=shop?"shop":essentials?"essentials":"wand";
            Bukkit.getPluginManager().registerEvent(event,listener,EventPriority.HIGHEST,(ignored,sale)->{
                // ESGUI API event subclasses share their base class's HandlerList.
                if(!event.isInstance(sale)||failed.get()||!benefits.sellingEnabled(source))return;
                try {handler.handle(sale);}
                catch(ReflectiveOperationException|RuntimeException failure){if(failed.compareAndSet(false,true))plugin.getLogger().warning("Team selling bonus disabled for "+name+" after an incompatible API call: "+failure);}
            },plugin,true);
            hooks.put(name,new Hook(source,listener,failed));
            plugin.getLogger().info("Team money boost hooked into "+name+" sales.");
        }catch(ReflectiveOperationException|LinkageError failure){plugin.getLogger().warning("Could not hook Team Benefits into "+name+": "+failure);}
    }
    @FunctionalInterface interface SaleHandler {void handle(Event event)throws ReflectiveOperationException;}
    SaleHandler essentialsHandler(Class<?> type)throws ReflectiveOperationException {
        Method player=type.getMethod("getPlayer"),cause=type.getMethod("getCause"),oldBalance=type.getMethod("getOldBalance"),newBalance=type.getMethod("getNewBalance"),setBalance=type.getMethod("setNewBalance",java.math.BigDecimal.class);
        return event->{
            if(!String.valueOf(cause.invoke(event)).equals("COMMAND_SELL"))return;
            Player seller=(Player)player.invoke(event);if(seller==null)return;
            double multiplier=benefits.moneyMultiplier(seller.getUniqueId());if(multiplier<=1)return;
            java.math.BigDecimal before=(java.math.BigDecimal)oldBalance.invoke(event),after=(java.math.BigDecimal)newBalance.invoke(event);
            java.math.BigDecimal earned=after.subtract(before);if(earned.signum()<=0)return;
            setBalance.invoke(event,before.add(earned.multiply(java.math.BigDecimal.valueOf(multiplier))));
        };
    }
    SaleHandler shopHandler(Class<?> type)throws ReflectiveOperationException {
        Method player=type.getMethod("getPlayer"),transaction=type.getMethod("getTransactionType"),prices=type.getMethod("getPrices"),price=type.getMethod("getPrice"),setPrice=type.getMethod("setPrice",double.class),item=type.getMethod("getShopItem");
        Method itemEconomy=item.getReturnType().getMethod("getEcoType");
        Method economyType=itemEconomy.getReturnType().getMethod("getType");
        return event->{
            if(event instanceof Cancellable cancellable&&cancellable.isCancelled())return;
            if(!SALES.contains(String.valueOf(transaction.invoke(event))))return;
            Player seller=(Player)player.invoke(event);if(seller==null)return;
            double multiplier=benefits.moneyMultiplier(seller.getUniqueId());if(multiplier<=1)return;
            @SuppressWarnings("unchecked") Map<Object,Double> totals=(Map<Object,Double>)prices.invoke(event);
            if(totals!=null&&!totals.isEmpty()) {
                for(var entry:totals.entrySet())if(vaultCurrency(economyType.invoke(entry.getKey())))entry.setValue(boost(entry.getValue(),multiplier));
            } else {
                Object shopItem=item.invoke(event);if(shopItem==null)return;
                if(vaultCurrency(economyType.invoke(itemEconomy.invoke(shopItem))))setPrice.invoke(event,boost(((Number)price.invoke(event)).doubleValue(),multiplier));
            }
        };
    }
    SaleHandler wandHandler(Class<?> type,Plugin target)throws ReflectiveOperationException {
        Field hooks=target.getClass().getField("HOOKS");Object config=hooks.get(null);
        Method getString=config.getClass().getMethod("getString",String.class);
        return wandHandler(type,()->{
            try{return "Vault".equalsIgnoreCase(String.valueOf(getString.invoke(hooks.get(null),"hooks.economy-plugin")));}
            catch(ReflectiveOperationException failure){return false;}
        });
    }
    SaleHandler wandHandler(Class<?> type,java.util.function.BooleanSupplier usesVault)throws ReflectiveOperationException {
        Method player=type.getMethod("getPlayer"),money=type.getMethod("getMoneyMade"),setMoney=type.getMethod("setMoneyMade",double.class),items=type.getMethod("getItemsSold");
        return event->{
            if(!usesVault.getAsBoolean()||((Number)items.invoke(event)).intValue()<=0)return;
            Player seller=(Player)player.invoke(event);if(seller==null)return;
            double multiplier=benefits.moneyMultiplier(seller.getUniqueId());if(multiplier>1)setMoney.invoke(event,boost(((Number)money.invoke(event)).doubleValue(),multiplier));
        };
    }
    private static boolean vaultCurrency(Object type){return type instanceof Enum<?> value&&value.name().equals("VAULT");}
    private static double boost(double price,double multiplier){double result=price*multiplier;return price>0&&Double.isFinite(price)&&Double.isFinite(result)?result:price;}
    @Override public void close(){for(Hook hook:hooks.values())HandlerList.unregisterAll(hook.listener());hooks.clear();HandlerList.unregisterAll(this);}
}
