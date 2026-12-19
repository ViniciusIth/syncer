package dev.viniciusith.syncer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.viniciusith.syncer.core.SyncTestFixtures.configEntry;
import static dev.viniciusith.syncer.core.SyncTestFixtures.jarBytes;
import static dev.viniciusith.syncer.core.SyncTestFixtures.manifest;
import static dev.viniciusith.syncer.core.SyncTestFixtures.modEntry;
import static dev.viniciusith.syncer.core.SyncTestFixtures.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncPlannerTest {
    @Test
    void plansFreshInstallWithoutModifyingFiles(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        Path scratch = tempDir.resolve("scratch");
        Files.createDirectories(mods);
        Files.createDirectories(mods.resolve("subdir.jar"));
        TestJars.writeModJar(mods, "extra.jar", "extra", "1.0", "Extra");
        Files.writeString(mods.resolve("notes.txt"), "not a jar");
        Files.writeString(mods.resolve("unreadable.jar"), "not a zip");
        byte[] extraBefore = Files.readAllBytes(mods.resolve("extra.jar"));

        byte[] alpha = jarBytes(scratch, "alpha", "1.0");
        byte[] beta = jarBytes(scratch, "beta", "1.0");
        byte[] cfg = "config-content".getBytes(StandardCharsets.UTF_8);
        SyncManifest manifest = manifest("server-1", "rev-1", List.of(
                modEntry("alpha.jar", "alpha", alpha, false),
                modEntry("beta.jar", "beta", beta, true)),
                List.of(configEntry("nested/mod.toml", cfg)));

        SyncPlan plan = SyncPlanner.plan(manifest, mods, config,
                InstallState.empty("server-1"));

        assertEquals(3, plan.actions().size());
        assertEquals(3, plan.downloadCount());
        assertEquals(0, plan.removeCount());
        assertEquals((long) alpha.length + beta.length + cfg.length, plan.totalDownloadBytes());
        assertTrue(plan.requiresRestart());
        assertFalse(plan.isEmpty());
        assertEquals(List.of("config/nested/mod.toml", "mods/alpha.jar", "mods/beta.jar"),
                plan.actions().stream().map(PlannedAction::targetPath).toList());
        PlannedAction configAction = plan.actions().get(0);
        assertEquals(FileKind.CONFIG, configAction.kind());
        assertEquals(ActionType.INSTALL, configAction.type());
        assertEquals(Hashing.sha256Hex(cfg), configAction.sourceSha256());
        assertEquals(cfg.length, configAction.size());
        PlannedAction modAction = plan.actions().get(1);
        assertEquals(FileKind.MOD, modAction.kind());
        assertEquals(ActionType.INSTALL, modAction.type());
        assertEquals(Hashing.sha256Hex(alpha), modAction.sourceSha256());
        assertEquals(alpha.length, modAction.size());

        // Planning must not modify any files.
        assertFalse(Files.exists(mods.resolve("alpha.jar")));
        assertFalse(Files.exists(mods.resolve("beta.jar")));
        assertFalse(Files.exists(config.resolve("nested/mod.toml")));
        assertArrayEquals(extraBefore, Files.readAllBytes(mods.resolve("extra.jar")));
        assertEquals("not a jar", Files.readString(mods.resolve("notes.txt")));
        assertTrue(Files.isDirectory(mods.resolve("subdir.jar")));
    }

    @Test
    void sameNameSameShaIsUpToDateAndDifferentShaReplaces(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        Path scratch = tempDir.resolve("scratch");
        byte[] v1 = jarBytes(scratch, "alpha", "1.0");
        byte[] v2 = jarBytes(scratch, "alpha", "2.0");
        write(mods.resolve("alpha.jar"), v1);

        SyncManifest v1Manifest = manifest("server-1", "r1",
                List.of(modEntry("alpha.jar", "alpha", v1, false)), List.of());
        SyncPlan upToDate = SyncPlanner.plan(v1Manifest, mods, config, InstallState.empty("server-1"));
        assertTrue(upToDate.isEmpty());
        assertFalse(upToDate.requiresRestart());
        assertEquals(0, upToDate.downloadCount());
        assertEquals(0, upToDate.removeCount());
        assertEquals(0, upToDate.totalDownloadBytes());

        SyncManifest v2Manifest = manifest("server-1", "r2",
                List.of(modEntry("alpha.jar", "alpha", v2, false)), List.of());
        SyncPlan replace = SyncPlanner.plan(v2Manifest, mods, config, InstallState.empty("server-1"));
        assertEquals(1, replace.actions().size());
        PlannedAction action = replace.actions().get(0);
        assertEquals(ActionType.REPLACE, action.type());
        assertEquals("mods/alpha.jar", action.targetPath());
        assertEquals(Hashing.sha256Hex(v2), action.sourceSha256());
        assertEquals(v2.length, action.size());
        assertEquals(1, replace.downloadCount());
        assertEquals(0, replace.removeCount());
    }

    @Test
    void conflictingModIdDifferentFileNameRemovesOldAndInstallsNew(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        Path scratch = tempDir.resolve("scratch");
        byte[] oldBytes = jarBytes(scratch, "alpha", "1.0");
        byte[] newBytes = jarBytes(scratch, "alpha", "2.0");
        write(mods.resolve("old-alpha.jar"), oldBytes);

        SyncManifest manifest = manifest("server-1", "r2",
                List.of(modEntry("new-alpha.jar", "alpha", newBytes, false)), List.of());
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, InstallState.empty("server-1"));

        assertEquals(2, plan.actions().size());
        assertEquals(List.of("mods/new-alpha.jar", "mods/old-alpha.jar"),
                plan.actions().stream().map(PlannedAction::targetPath).toList());
        PlannedAction install = plan.actions().get(0);
        assertEquals(ActionType.INSTALL, install.type());
        assertEquals(FileKind.MOD, install.kind());
        assertEquals(Hashing.sha256Hex(newBytes), install.sourceSha256());
        PlannedAction remove = plan.actions().get(1);
        assertEquals(ActionType.REMOVE, remove.type());
        assertEquals(FileKind.MOD, remove.kind());
        assertNull(remove.sourceSha256());
        assertEquals(0, remove.size());
        assertEquals("old-alpha.jar", remove.displayName());
        assertEquals(1, plan.downloadCount());
        assertEquals(1, plan.removeCount());
        assertEquals(newBytes.length, plan.totalDownloadBytes());
    }

    @Test
    void sameContentDifferentFileNameStillReplacesByFileName(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        Path scratch = tempDir.resolve("scratch");
        byte[] shared = jarBytes(scratch, "alpha", "1.0");
        write(mods.resolve("old-alpha.jar"), shared);

        SyncManifest manifest = manifest("server-1", "r1",
                List.of(modEntry("new-alpha.jar", "alpha", shared, false)), List.of());
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, InstallState.empty("server-1"));

        assertEquals(2, plan.actions().size());
        assertEquals(ActionType.INSTALL, plan.actions().get(0).type());
        assertEquals("mods/new-alpha.jar", plan.actions().get(0).targetPath());
        assertEquals(ActionType.REMOVE, plan.actions().get(1).type());
        assertEquals("mods/old-alpha.jar", plan.actions().get(1).targetPath());
    }

    @Test
    void upToDateSameNameStillRemovesOtherConflictingJar(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        Path scratch = tempDir.resolve("scratch");
        byte[] alpha = jarBytes(scratch, "alpha", "2.0");
        byte[] oldAlpha = jarBytes(scratch, "alpha", "1.0");
        write(mods.resolve("alpha.jar"), alpha);
        write(mods.resolve("old-alpha.jar"), oldAlpha);

        SyncManifest manifest = manifest("server-1", "r2",
                List.of(modEntry("alpha.jar", "alpha", alpha, false)), List.of());
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, InstallState.empty("server-1"));

        assertEquals(1, plan.actions().size());
        PlannedAction action = plan.actions().get(0);
        assertEquals(ActionType.REMOVE, action.type());
        assertEquals("mods/old-alpha.jar", action.targetPath());
        assertEquals(0, plan.downloadCount());
        assertEquals(1, plan.removeCount());
    }

    @Test
    void preservesExtrasAndNeverRemovesSyncerJar(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        Path scratch = tempDir.resolve("scratch");
        byte[] alpha = jarBytes(scratch, "alpha", "2.0");
        byte[] oldAlpha = jarBytes(scratch, "alpha", "1.0");
        byte[] syncerBytes = jarBytes(scratch, "syncer", "1.0");
        byte[] addonBytes = jarBytes(scratch, "addon", "1.0");
        TestJars.writeModJar(mods, "extra.jar", "extra", "1.0", "Extra");
        write(mods.resolve("old-alpha.jar"), oldAlpha);
        write(mods.resolve("syncer-1.0.jar"), syncerBytes);
        write(mods.resolve("syncer.jar"), syncerBytes);
        write(mods.resolve("syncer-addon.jar"), addonBytes);
        Files.writeString(mods.resolve("syncer-unreadable.jar"), "not a zip");

        SyncManifest manifest = manifest("server-1", "r2",
                List.of(modEntry("alpha.jar", "alpha", alpha, false)), List.of());
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, InstallState.empty("server-1"));

        assertEquals(List.of("mods/alpha.jar", "mods/old-alpha.jar"),
                plan.actions().stream().map(PlannedAction::targetPath).toList());
        assertEquals(ActionType.INSTALL, plan.actions().get(0).type());
        assertEquals(ActionType.REMOVE, plan.actions().get(1).type());
        assertTrue(Files.exists(mods.resolve("extra.jar")));
        assertTrue(Files.exists(mods.resolve("syncer-1.0.jar")));
        assertTrue(Files.exists(mods.resolve("syncer.jar")));
        assertTrue(Files.exists(mods.resolve("syncer-addon.jar")));
        assertTrue(Files.exists(mods.resolve("syncer-unreadable.jar")));
    }

    @Test
    void unreadableLocalJarIsReplacedBySameFileName(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        Path scratch = tempDir.resolve("scratch");
        Files.createDirectories(mods);
        Files.writeString(mods.resolve("broken.jar"), "not a zip");
        Files.writeString(mods.resolve("broken-extra.jar"), "not a zip either");
        byte[] replacement = jarBytes(scratch, "broken", "1.0");

        SyncManifest manifest = manifest("server-1", "r1",
                List.of(modEntry("broken.jar", "broken", replacement, false)), List.of());
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, InstallState.empty("server-1"));

        assertEquals(1, plan.actions().size());
        assertEquals(ActionType.REPLACE, plan.actions().get(0).type());
        assertEquals("mods/broken.jar", plan.actions().get(0).targetPath());
    }

    @Test
    void plansConfigInstallReplaceAndSkipsUpToDate(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        byte[] sameContent = "same".getBytes(StandardCharsets.UTF_8);
        byte[] oldContent = "old".getBytes(StandardCharsets.UTF_8);
        byte[] newContent = "new-content".getBytes(StandardCharsets.UTF_8);
        byte[] missingContent = "missing".getBytes(StandardCharsets.UTF_8);
        write(config.resolve("same.toml"), sameContent);
        write(config.resolve("existing.toml"), oldContent);

        SyncManifest manifest = manifest("server-1", "r1", List.of(), List.of(
                configEntry("same.toml", sameContent),
                configEntry("existing.toml", newContent),
                configEntry("nested/new.toml", missingContent)));
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, InstallState.empty("server-1"));

        assertEquals(2, plan.actions().size());
        assertEquals(List.of("config/existing.toml", "config/nested/new.toml"),
                plan.actions().stream().map(PlannedAction::targetPath).toList());
        assertEquals(ActionType.REPLACE, plan.actions().get(0).type());
        assertEquals(ActionType.INSTALL, plan.actions().get(1).type());
        assertEquals(FileKind.CONFIG, plan.actions().get(0).kind());
        assertEquals(Hashing.sha256Hex(newContent), plan.actions().get(0).sourceSha256());
        assertEquals(2, plan.downloadCount());
        assertEquals(0, plan.removeCount());
        assertEquals((long) newContent.length + missingContent.length, plan.totalDownloadBytes());
        assertEquals(new String(oldContent, StandardCharsets.UTF_8), Files.readString(config.resolve("existing.toml")));
    }

    @Test
    void removesStaleTrackedFilesOnlyWhenUserUnmodified(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        Path scratch = tempDir.resolve("scratch");
        byte[] stale = jarBytes(scratch, "stale", "1.0");
        byte[] modifiedOriginal = jarBytes(scratch, "modified", "1.0");
        byte[] modifiedNow = jarBytes(scratch, "modified", "2.0");
        byte[] configOld = "old-config".getBytes(StandardCharsets.UTF_8);
        byte[] configModifiedNow = "modified-config".getBytes(StandardCharsets.UTF_8);
        byte[] syncerBytes = jarBytes(scratch, "syncer", "1.0");
        write(mods.resolve("stale.jar"), stale);
        write(mods.resolve("modified.jar"), modifiedNow);
        write(mods.resolve("syncer-1.0.jar"), syncerBytes);
        write(config.resolve("old.toml"), configOld);
        write(config.resolve("modified.toml"), configModifiedNow);

        Map<String, String> previousFiles = Map.of(
                "mods/stale.jar", Hashing.sha256Hex(stale),
                "mods/modified.jar", Hashing.sha256Hex(modifiedOriginal),
                "mods/missing.jar", "b".repeat(64),
                "mods/syncer-1.0.jar", Hashing.sha256Hex(syncerBytes),
                "config/old.toml", Hashing.sha256Hex(configOld),
                "config/modified.toml", "c".repeat(64));
        InstallState previous = new InstallState(InstallState.FILE_VERSION, "server-1", "r1", previousFiles);
        SyncManifest manifest = manifest("server-1", "r2", List.of(), List.of());

        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);

        assertEquals(List.of("config/old.toml", "mods/stale.jar"),
                plan.actions().stream().map(PlannedAction::targetPath).toList());
        for (PlannedAction action : plan.actions()) {
            assertEquals(ActionType.REMOVE, action.type());
            assertNull(action.sourceSha256());
            assertEquals(0, action.size());
        }
        assertEquals(0, plan.downloadCount());
        assertEquals(2, plan.removeCount());
        assertFalse(modifiedNow.length == 0);
        // Files are untouched by planning.
        assertTrue(Files.exists(mods.resolve("modified.jar")));
        assertTrue(Files.exists(config.resolve("modified.toml")));
        assertTrue(Files.exists(mods.resolve("syncer-1.0.jar")));
    }

    @Test
    void deduplicatesRemovesAndSortsActions(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        Path scratch = tempDir.resolve("scratch");
        byte[] new1 = jarBytes(scratch, "alpha", "2.0");
        byte[] new2 = jarBytes(scratch, "beta", "2.0");
        String twoModsToml = TestJars.singleModToml("alpha", "1.0", "Mod alpha")
                + "\n" + TestJars.singleModToml("beta", "1.0", "Mod beta");
        TestJars.writeJar(mods.resolve("old.jar"), Map.of(TestJars.NEOFORGE_TOML, twoModsToml));
        byte[] oldActual = Files.readAllBytes(mods.resolve("old.jar"));

        // Both manifest mods conflict with the single local file via modId overlap.
        SyncManifest manifest = manifest("server-1", "r2", List.of(
                new ModEntry("zeta.jar", List.of("alpha"), "Mod alpha", "2.0",
                        Hashing.sha256Hex(new1), new1.length, false),
                new ModEntry("alpha.jar", List.of("beta"), "Mod beta", "2.0",
                        Hashing.sha256Hex(new2), new2.length, false)),
                List.of(configEntry("z.toml", "z".getBytes(StandardCharsets.UTF_8)),
                        configEntry("a.toml", "a".getBytes(StandardCharsets.UTF_8))));
        InstallState previous = new InstallState(InstallState.FILE_VERSION, "server-1", "r1",
                Map.of("mods/old.jar", Hashing.sha256Hex(oldActual)));

        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);

        List<String> targets = plan.actions().stream().map(PlannedAction::targetPath).toList();
        assertEquals(targets.stream().sorted().toList(), targets);
        assertEquals(Set.of("config/a.toml", "config/z.toml", "mods/alpha.jar", "mods/old.jar", "mods/zeta.jar"),
                Set.copyOf(targets));
        assertEquals(5, plan.actions().size());
        assertEquals(4, plan.downloadCount());
        assertEquals(1, plan.removeCount());
    }

    @Test
    void rejectsMismatchedPreviousStateAndSyncerManifestMods(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        Path scratch = tempDir.resolve("scratch");
        byte[] alpha = jarBytes(scratch, "alpha", "1.0");
        SyncManifest manifest = manifest("server-1", "r1",
                List.of(modEntry("alpha.jar", "alpha", alpha, false)), List.of());
        InstallState otherServer = InstallState.empty("server-2");
        assertThrows(IllegalArgumentException.class,
                () -> SyncPlanner.plan(manifest, mods, config, otherServer));

        ModEntry syncerByModId = new ModEntry("not-syncer-name.jar", List.of("syncer"), "Syncer", "1.0",
                Hashing.sha256Hex(alpha), alpha.length, false);
        SyncManifest badManifest = manifest("server-1", "r1", List.of(syncerByModId), List.of());
        assertThrows(IllegalArgumentException.class,
                () -> SyncPlanner.plan(badManifest, mods, config, InstallState.empty("server-1")));

        ModEntry syncerByName = new ModEntry("syncer-1.0.jar", List.of("syncer"), "Syncer", "1.0",
                Hashing.sha256Hex(alpha), alpha.length, false);
        SyncManifest badNameManifest = manifest("server-1", "r1", List.of(syncerByName), List.of());
        assertThrows(IllegalArgumentException.class,
                () -> SyncPlanner.plan(badNameManifest, mods, config, InstallState.empty("server-1")));

        ModEntry thirdParty = new ModEntry("syncer-addon.jar", List.of("addon"), "Addon", "1.0",
                Hashing.sha256Hex(alpha), alpha.length, false);
        SyncManifest addonManifest = manifest("server-1", "r1", List.of(thirdParty), List.of());
        SyncPlan addonPlan = SyncPlanner.plan(addonManifest, mods, config, InstallState.empty("server-1"));
        assertEquals(List.of("mods/syncer-addon.jar"),
                addonPlan.actions().stream().map(PlannedAction::targetPath).toList());
        assertEquals(ActionType.INSTALL, addonPlan.actions().get(0).type());
    }

    @Test
    void ignoresCorruptExtraJarsWithoutNeedingTheirHash(@TempDir Path tempDir) throws Exception {
        Path mods = tempDir.resolve("game/mods");
        Path config = tempDir.resolve("game/config");
        Path scratch = tempDir.resolve("scratch");
        byte[] alpha = jarBytes(scratch, "alpha", "1.0");
        write(mods.resolve("broken-extra.jar"), "not a zip".getBytes(StandardCharsets.UTF_8));
        write(mods.resolve("syncer-foo.jar"), "not a zip either".getBytes(StandardCharsets.UTF_8));

        SyncManifest manifest = manifest("server-1", "r1",
                List.of(modEntry("alpha.jar", "alpha", alpha, false)), List.of());
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, InstallState.empty("server-1"));

        assertEquals(List.of("mods/alpha.jar"),
                plan.actions().stream().map(PlannedAction::targetPath).toList());
        assertEquals(ActionType.INSTALL, plan.actions().get(0).type());
        assertEquals(0, plan.removeCount());
        assertTrue(Files.exists(mods.resolve("broken-extra.jar")));
        assertTrue(Files.exists(mods.resolve("syncer-foo.jar")));
    }

    private static void assertArrayEquals(byte[] expected, byte[] actual) {
        org.junit.jupiter.api.Assertions.assertArrayEquals(expected, actual);
    }
}
