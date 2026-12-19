package dev.viniciusith.syncer.client;

import net.minecraft.client.multiplayer.ServerData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Optional;

/**
 * Locates the captured {@link ServerData} on the anonymous status-response
 * listener without relying on its synthetic field name, which differs between
 * development and production (remapped) runtimes.
 */
public final class SyncerServerDataAccess {
    private static final Logger LOGGER = LoggerFactory.getLogger(SyncerServerDataAccess.class);
    private static final ClassValue<Optional<Field>> SERVER_DATA_FIELD = new ClassValue<>() {
        @Override
        protected Optional<Field> computeValue(Class<?> type) {
            Field match = null;
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (!ServerData.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                if (match != null) {
                    LOGGER.warn("Multiple ServerData fields found on {}; using '{}'",
                            type.getName(), match.getName());
                    break;
                }
                match = field;
            }
            if (match == null) {
                LOGGER.warn("No captured ServerData field found on {}", type.getName());
                return Optional.empty();
            }
            try {
                match.setAccessible(true);
            } catch (RuntimeException e) {
                LOGGER.warn("Could not access ServerData field '{}' on {}: {}",
                        match.getName(), type.getName(), e.toString());
                return Optional.empty();
            }
            return Optional.of(match);
        }
    };

    private SyncerServerDataAccess() {
    }

    /**
     * @return the captured {@link ServerData}, or {@code null} if it could not be read
     */
    public static ServerData findServerData(Object listener) {
        if (listener == null) {
            return null;
        }
        try {
            Optional<Field> field = SERVER_DATA_FIELD.get(listener.getClass());
            if (field.isEmpty()) {
                return null;
            }
            Object value = field.get().get(listener);
            if (value instanceof ServerData serverData) {
                return serverData;
            }
            if (value != null) {
                LOGGER.warn("Captured field on {} is not a ServerData: {}",
                        listener.getClass().getName(), value.getClass().getName());
            }
            return null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.warn("Could not read captured ServerData from {}: {}",
                    listener.getClass().getName(), e.toString());
            return null;
        }
    }
}
