package dev.viniciusith.syncer.core;

/**
 * One filesystem action computed by {@link SyncPlanner}. {@code targetPath} is
 * client-relative ({@code mods/<file>.jar} or {@code config/<path>}).
 */
public record PlannedAction(
        FileKind kind,
        ActionType type,
        String targetPath,
        String sourceSha256,
        long size,
        String displayName
) {
    public PlannedAction {
        Validation.requireNonNull(kind, "kind");
        Validation.requireNonNull(type, "type");
        SyncTargets.validateTargetPath(kind, targetPath);
        Validation.requireNonBlank(displayName, "displayName");
        if (type == ActionType.REMOVE) {
            if (sourceSha256 != null) {
                throw new IllegalArgumentException("sourceSha256 must be null for REMOVE actions");
            }
            if (size != 0) {
                throw new IllegalArgumentException("size must be 0 for REMOVE actions");
            }
        } else {
            Validation.requireSha256(sourceSha256, "sourceSha256");
            long max = kind == FileKind.MOD ? SyncProtocol.MAX_MOD_JAR_BYTES : SyncProtocol.MAX_CONFIG_BYTES;
            Validation.requireSize(size, max, "size");
        }
    }
}
