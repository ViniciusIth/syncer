package dev.viniciusith.syncer.server;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import dev.viniciusith.syncer.core.ModMode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Registers the {@code /syncer} administrative commands.
 */
public final class SyncerCommands {
    private static final List<String> MODE_COMPLETIONS = List.of(
            ModMode.SYNC.jsonName(),
            ModMode.SERVER_ONLY.jsonName());

    private SyncerCommands() {
    }

    public static void register(RegisterCommandsEvent event) {
        register(event.getDispatcher());
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        int permissionLevel = ServerSyncService.adminPermissionLevel();
        dispatcher.register(Commands.literal("syncer")
                .requires(source -> source.hasPermission(permissionLevel))
                .then(Commands.literal("status")
                        .executes(SyncerCommands::status))
                .then(Commands.literal("reload")
                        .executes(SyncerCommands::reload))
                .then(Commands.literal("set")
                        .then(Commands.argument("fileName", StringArgumentType.string())
                                .suggests(SyncerCommands::suggestServerMods)
                                .then(Commands.argument("mode", StringArgumentType.word())
                                        .suggests(SyncerCommands::suggestModes)
                                        .executes(SyncerCommands::setMode)))));
    }

    private static int status(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        Optional<ServerSyncService> service = ServerSyncService.current();
        if (service.isEmpty()) {
            source.sendFailure(Component.translatable("syncer.command.no_service"));
            return 0;
        }
        source.sendSuccess(() -> Component.literal(service.get().statusSummary()), false);
        return 1;
    }

    private static int reload(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        Optional<ServerSyncService> service = ServerSyncService.current();
        if (service.isEmpty()) {
            source.sendFailure(Component.translatable("syncer.command.no_service"));
            return 0;
        }
        try {
            service.get().reload();
            String revision = service.get().resolvedManifest().manifest().revision();
            source.sendSuccess(() -> Component.translatable("syncer.command.reload.success", revision), true);
            return 1;
        } catch (Exception e) {
            String message = errorMessage(e);
            source.sendFailure(Component.translatable("syncer.command.reload.failed", message));
            return 0;
        }
    }

    private static int setMode(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        String fileName = StringArgumentType.getString(context, "fileName");
        String modeValue = StringArgumentType.getString(context, "mode");
        ModMode mode;
        try {
            mode = ModMode.parse(modeValue);
        } catch (IllegalArgumentException e) {
            source.sendFailure(Component.translatable("syncer.command.set.invalid_mode", modeValue));
            return 0;
        }
        Optional<ServerSyncService> service = ServerSyncService.current();
        if (service.isEmpty()) {
            source.sendFailure(Component.translatable("syncer.command.no_service"));
            return 0;
        }
        try {
            service.get().setModMode(fileName, mode);
            source.sendSuccess(
                    () -> Component.translatable("syncer.command.set.success", fileName, mode.jsonName()),
                    true);
            return 1;
        } catch (Exception e) {
            String message = errorMessage(e);
            source.sendFailure(Component.translatable("syncer.command.set.failed", fileName, message));
            return 0;
        }
    }

    private static CompletableFuture<Suggestions> suggestServerMods(
            CommandContext<CommandSourceStack> context, SuggestionsBuilder builder) {
        List<String> names = ServerSyncService.current()
                .map(ServerSyncService::serverModFileNames)
                .orElse(List.of());
        return SharedSuggestionProvider.suggest(names, builder);
    }

    private static CompletableFuture<Suggestions> suggestModes(
            CommandContext<CommandSourceStack> context, SuggestionsBuilder builder) {
        return SharedSuggestionProvider.suggest(MODE_COMPLETIONS, builder);
    }

    private static String errorMessage(Throwable t) {
        String message = t.getMessage();
        if (message == null || message.isBlank()) {
            return t.getClass().getSimpleName();
        }
        return message;
    }
}
