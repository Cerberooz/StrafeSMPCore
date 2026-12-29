package cerberooz.cerberooz.strafeSMPCore.claimables;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.time.Duration;
import java.util.List;
import java.util.function.BiConsumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;

final class ConversionDialog {
    static Component exchange(Component trial, Component voucher) {
        return Component.empty().append(trial)
                .append(Component.text(" → ", NamedTextColor.GRAY)).append(voucher);
    }

    static void show(Player player, Component trial, Component voucher, BiConsumer<Player, Boolean> response) {
        var options = ClickCallback.Options.builder().uses(1).lifetime(Duration.ofSeconds(60)).build();
        var convert = ActionButton.create(Component.text("Convert to Kit Voucher", NamedTextColor.GREEN),
                Component.text("Exchange this trial for the voucher shown above."), 170,
                DialogAction.customClick((view, audience) -> {
                    if (audience instanceof Player actor) response.accept(actor, true);
                }, options));
        var keep = ActionButton.create(Component.text("Keep Rank Trial", NamedTextColor.RED),
                Component.text("Keep your trial without using it."), 150,
                DialogAction.customClick((view, audience) -> {
                    if (audience instanceof Player actor) response.accept(actor, false);
                }, options));
        player.showDialog(Dialog.create(builder -> builder.empty()
                .base(DialogBase.builder(Component.text("Convert Rank Trial?", NamedTextColor.AQUA))
                        .canCloseWithEscape(false).body(List.of(
                                DialogBody.plainMessage(Component.text("You already own this rank permanently.", NamedTextColor.WHITE), 320),
                                DialogBody.plainMessage(exchange(trial, voucher), 320),
                                DialogBody.plainMessage(Component.text("Convert this trial to receive the kit voucher?", NamedTextColor.GRAY), 320)))
                        .build())
                // Confirmation dialogs put yes/no in the screen footer. Multi-action
                // keeps these same guarded callbacks directly after the body instead.
                .type(DialogType.multiAction(List.of(convert, keep), null, 2))));
    }
}
