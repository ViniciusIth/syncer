package dev.viniciusith.syncer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static dev.viniciusith.syncer.core.SyncTestFixtures.configEntry;
import static dev.viniciusith.syncer.core.SyncTestFixtures.jarBytes;
import static dev.viniciusith.syncer.core.SyncTestFixtures.manifest;
import static dev.viniciusith.syncer.core.SyncTestFixtures.modEntry;
import static dev.viniciusith.syncer.core.SyncTestFixtures.write;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncInstallerTest {
    @Test
    void appliesFullPlanBacksUpFilesAndUpdatesState(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path stateDir = data.resolve("state");
        Path scratch = tempDir.resolve("scratch");

        byte[] alphaOld = jarBytes(scratch, "alpha", "1.0");
        byte[] alphaNew = jarBytes(scratch, "alpha", "2.0");
        byte[] gammaOld = jarBytes(scratch, "gamma", "1.0");
        byte[] gammaNew = jarBytes(scratch, "gamma", "2.0");
        byte[] extra = jarBytes(scratch, "extra", "1.0");
        byte[] syncerJar = jarBytes(scratch, "other", "1.0");
        byte[] stale = jarBytes(scratch, "stale", "1.0");
        byte[] oldKeep = "old-keep".getBytes(StandardCharsets.UTF_8);
        byte[] newKeep = "new-keep".getBytes(StandardCharsets.UTF_8);
        byte[] nested = "nested-new".getBytes(StandardCharsets.UTF_8);
        byte[] userNow = "user-modified".getBytes(StandardCharsets.UTF_8);

        write(mods.resolve("old-alpha.jar"), alphaOld);
        write(mods.resolve("replace-me.jar"), gammaOld);
        write(mods.resolve("extra.jar"), extra);
        write(mods.resolve("syncer-1.0.jar"), syncerJar);
        write(mods.resolve("stale.jar"), stale);
        write(config.resolve("keep.toml"), oldKeep);
        write(config.resolve("user.toml"), userNow);

        SyncManifest manifest = manifest("server-1", "rev-2", List.of(
                modEntry("new-alpha.jar", "alpha", alphaNew, false),
                modEntry("replace-me.jar", "gamma", gammaNew, false)),
                List.of(configEntry("keep.toml", newKeep),
                        configEntry("nested/new.toml", nested)));

        InstallState previous = new InstallState(InstallState.FILE_VERSION, "server-1", "rev-1", Map.of(
                "mods/stale.jar", Hashing.sha256Hex(stale),
                "mods/replace-me.jar", Hashing.sha256Hex(gammaOld),
                "config/keep.toml", Hashing.sha256Hex(oldKeep),
                "config/user.toml", "d".repeat(64)));

        InstallStateStore store = new InstallStateStore(stateDir);
        SyncInstaller installer = new SyncInstaller(mods, config, data, store);
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);
        assertEquals(List.of(
                        "config/keep.toml",
                        "config/nested/new.toml",
                        "mods/new-alpha.jar",
                        "mods/old-alpha.jar",
                        "mods/replace-me.jar",
                        "mods/stale.jar"),
                plan.actions().stream().map(PlannedAction::targetPath).toList());
        assertEquals(4, plan.downloadCount());
        assertEquals(2, plan.removeCount());

        Map<String, byte[]> downloads = new LinkedHashMap<>();
        downloads.put(Hashing.sha256Hex(alphaNew), alphaNew);
        downloads.put(Hashing.sha256Hex(gammaNew), gammaNew);
        downloads.put(Hashing.sha256Hex(newKeep), newKeep);
        downloads.put(Hashing.sha256Hex(nested), nested);
        List<String> downloadedShas = new ArrayList<>();
        FileDownloader downloader = (sha, expectedSize, destination) -> {
            downloadedShas.add(sha);
            SyncTestFixtures.downloader(downloads).download(sha, expectedSize, destination);
        };
        List<String> downloadEvents = new ArrayList<>();
        List<String> applyEvents = new ArrayList<>();
        ProgressListener listener = new ProgressListener() {
            @Override
            public void onDownload(int completed, int total, String targetPath) {
                downloadEvents.add(completed + "/" + total + ":" + targetPath);
            }

            @Override
            public void onApply(int completed, int total, String targetPath) {
                applyEvents.add(completed + "/" + total + ":" + targetPath);
            }
        };

        InstallOutcome outcome = installer.apply(manifest, plan, previous, downloader, listener);

        assertEquals(4, downloadedShas.size());
        assertEquals(List.of(
                        "1/4:config/keep.toml",
                        "2/4:config/nested/new.toml",
                        "3/4:mods/new-alpha.jar",
                        "4/4:mods/replace-me.jar"),
                downloadEvents);
        assertEquals(List.of(
                        "1/6:mods/old-alpha.jar",
                        "2/6:mods/stale.jar",
                        "3/6:config/keep.toml",
                        "4/6:config/nested/new.toml",
                        "5/6:mods/new-alpha.jar",
                        "6/6:mods/replace-me.jar"),
                applyEvents);

        assertArrayEquals(alphaNew, Files.readAllBytes(mods.resolve("new-alpha.jar")));
        assertFalse(Files.exists(mods.resolve("old-alpha.jar")));
        assertArrayEquals(gammaNew, Files.readAllBytes(mods.resolve("replace-me.jar")));
        assertArrayEquals(extra, Files.readAllBytes(mods.resolve("extra.jar")));
        assertArrayEquals(syncerJar, Files.readAllBytes(mods.resolve("syncer-1.0.jar")));
        assertFalse(Files.exists(mods.resolve("stale.jar")));
        assertArrayEquals(newKeep, Files.readAllBytes(config.resolve("keep.toml")));
        assertArrayEquals(nested, Files.readAllBytes(config.resolve("nested/new.toml")));
        assertArrayEquals(userNow, Files.readAllBytes(config.resolve("user.toml")));

        assertFalse(Files.exists(data.resolve("staging/server-1")));
        Path backupDir = outcome.backupDir();
        assertTrue(backupDir.startsWith(data.resolve("backups/server-1")));
        assertTrue(backupDir.getFileName().toString().matches("\\d{8}-\\d{6}(-\\d+)?"));
        assertArrayEquals(alphaOld, Files.readAllBytes(backupDir.resolve("mods/old-alpha.jar")));
        assertArrayEquals(gammaOld, Files.readAllBytes(backupDir.resolve("mods/replace-me.jar")));
        assertArrayEquals(stale, Files.readAllBytes(backupDir.resolve("mods/stale.jar")));
        assertArrayEquals(oldKeep, Files.readAllBytes(backupDir.resolve("config/keep.toml")));
        assertFalse(Files.exists(backupDir.resolve("config/user.toml")));

        Map<String, String> expectedFiles = Map.of(
                "mods/new-alpha.jar", Hashing.sha256Hex(alphaNew),
                "mods/replace-me.jar", Hashing.sha256Hex(gammaNew),
                "config/keep.toml", Hashing.sha256Hex(newKeep),
                "config/nested/new.toml", Hashing.sha256Hex(nested));
        assertEquals("rev-2", outcome.state().revision());
        assertEquals(expectedFiles, outcome.state().files());
        assertEquals(outcome.state(), new InstallStateStore(stateDir).load("server-1"));
        assertTrue(Files.isRegularFile(stateDir.resolve("server-1.json")));
    }

    @Test
    void emptyPlanIsNoOpAndCreatesNothing(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path scratch = tempDir.resolve("scratch");
        byte[] alpha = jarBytes(scratch, "alpha", "1.0");
        byte[] cfg = "cfg".getBytes(StandardCharsets.UTF_8);
        write(mods.resolve("alpha.jar"), alpha);
        write(config.resolve("a.toml"), cfg);

        SyncManifest manifest = manifest("server-1", "new-rev",
                List.of(modEntry("alpha.jar", "alpha", alpha, false)),
                List.of(configEntry("a.toml", cfg)));
        InstallState previous = new InstallState(InstallState.FILE_VERSION, "server-1", "old-rev",
                Map.of("mods/alpha.jar", Hashing.sha256Hex(alpha)));
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);
        assertTrue(plan.isEmpty());
        assertFalse(plan.requiresRestart());

        Path stateDir = data.resolve("state");
        InstallStateStore store = new InstallStateStore(stateDir);
        SyncInstaller installer = new SyncInstaller(mods, config, data, store);
        List<String> events = new ArrayList<>();
        ProgressListener listener = new ProgressListener() {
            @Override
            public void onDownload(int completed, int total, String targetPath) {
                events.add("download");
            }

            @Override
            public void onApply(int completed, int total, String targetPath) {
                events.add("apply");
            }
        };

        InstallOutcome outcome = installer.apply(manifest, plan, previous,
                (sha, size, destination) -> {
                    throw new AssertionError("empty plan must not download");
                }, listener);

        assertEquals(previous, outcome.state());
        assertNull(outcome.backupDir());
        assertEquals(plan, outcome.plan());
        assertTrue(events.isEmpty());
        assertFalse(Files.exists(data));
        assertFalse(Files.exists(stateDir));
    }

    @Test
    void checksumMismatchLeavesOriginalsUntouchedAndCleansStaging(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path stateDir = data.resolve("state");
        Path scratch = tempDir.resolve("scratch");

        byte[] oldBytes = jarBytes(scratch, "alpha", "1.0");
        byte[] newBytes = jarBytes(scratch, "alpha", "2.0");
        byte[] newConfig = "new-config".getBytes(StandardCharsets.UTF_8);
        write(mods.resolve("alpha.jar"), oldBytes);

        SyncManifest manifest = manifest("server-1", "rev-2",
                List.of(modEntry("alpha.jar", "alpha", newBytes, false)),
                List.of(configEntry("new.toml", newConfig)));
        InstallState previous = InstallState.empty("server-1");
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);
        assertEquals(2, plan.downloadCount());

        byte[] corrupted = newBytes.clone();
        corrupted[corrupted.length - 1] ^= 0x01;
        Map<String, byte[]> downloads = Map.of(
                Hashing.sha256Hex(newBytes), corrupted,
                Hashing.sha256Hex(newConfig), newConfig);

        SyncInstaller installer = new SyncInstaller(mods, config, data,
                new InstallStateStore(stateDir));
        assertThrows(IOException.class,
                () -> installer.apply(manifest, plan, previous,
                        SyncTestFixtures.downloader(downloads), ProgressListener.NOOP));

        assertArrayEquals(oldBytes, Files.readAllBytes(mods.resolve("alpha.jar")));
        assertFalse(Files.exists(config.resolve("new.toml")));
        assertFalse(Files.exists(data.resolve("staging/server-1")));
        assertFalse(Files.exists(data.resolve("backups/server-1")));
        assertFalse(Files.exists(stateDir.resolve("server-1.json")));
        assertTrue(new InstallStateStore(stateDir).load("server-1").files().isEmpty());
    }

    @Test
    void downloadFailureLeavesEverythingUntouched(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path stateDir = data.resolve("state");
        Path scratch = tempDir.resolve("scratch");

        byte[] oldBytes = jarBytes(scratch, "alpha", "1.0");
        byte[] newBytes = jarBytes(scratch, "alpha", "2.0");
        byte[] newConfig = "new-config".getBytes(StandardCharsets.UTF_8);
        write(mods.resolve("alpha.jar"), oldBytes);

        SyncManifest manifest = manifest("server-1", "rev-2",
                List.of(modEntry("alpha.jar", "alpha", newBytes, false)),
                List.of(configEntry("new.toml", newConfig)));
        InstallState previous = InstallState.empty("server-1");
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);
        FileDownloader failingDownloader = (sha, expectedSize, destination) -> {
            if (sha.equals(Hashing.sha256Hex(newConfig))) {
                throw new IOException("simulated network failure");
            }
            Files.createDirectories(destination.getParent());
            Files.write(destination, newBytes);
        };

        SyncInstaller installer = new SyncInstaller(mods, config, data,
                new InstallStateStore(stateDir));
        assertThrows(IOException.class,
                () -> installer.apply(manifest, plan, previous, failingDownloader, ProgressListener.NOOP));

        assertArrayEquals(oldBytes, Files.readAllBytes(mods.resolve("alpha.jar")));
        assertFalse(Files.exists(config.resolve("new.toml")));
        assertFalse(Files.exists(data.resolve("staging/server-1")));
        assertFalse(Files.exists(data.resolve("backups/server-1")));
        assertFalse(Files.exists(stateDir.resolve("server-1.json")));
    }

    @Test
    void sizeMismatchFailsAndCleansStaging(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path stateDir = data.resolve("state");
        Path scratch = tempDir.resolve("scratch");
        byte[] newBytes = jarBytes(scratch, "alpha", "1.0");
        SyncManifest manifest = manifest("server-1", "rev-1",
                List.of(modEntry("alpha.jar", "alpha", newBytes, false)), List.of());
        InstallState previous = InstallState.empty("server-1");
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);
        FileDownloader shortDownloader = (sha, expectedSize, destination) -> {
            Files.createDirectories(destination.getParent());
            Files.write(destination, new byte[]{1, 2, 3});
        };
        SyncInstaller installer = new SyncInstaller(mods, config, data,
                new InstallStateStore(stateDir));

        assertThrows(IOException.class,
                () -> installer.apply(manifest, plan, previous, shortDownloader, ProgressListener.NOOP));

        assertFalse(Files.exists(mods.resolve("alpha.jar")));
        assertFalse(Files.exists(data.resolve("staging/server-1")));
        assertFalse(Files.exists(stateDir.resolve("server-1.json")));
    }

    @Test
    void rollbackRestoresOriginalsWhenApplyFails(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path stateDir = data.resolve("state");
        Path scratch = tempDir.resolve("scratch");

        byte[] oldA = jarBytes(scratch, "alpha", "1.0");
        byte[] newA = jarBytes(scratch, "alpha", "2.0");
        byte[] newB = jarBytes(scratch, "beta", "1.0");
        write(mods.resolve("alpha.jar"), oldA);

        SyncManifest manifest = manifest("server-1", "rev-2", List.of(
                modEntry("alpha.jar", "alpha", newA, false),
                modEntry("beta.jar", "beta", newB, false)), List.of());
        InstallState previous = InstallState.empty("server-1");
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);
        assertEquals(2, plan.downloadCount());

        // Force the second apply step to fail after the first one was already applied.
        Files.createDirectories(mods.resolve("beta.jar"));

        Map<String, byte[]> downloads = Map.of(
                Hashing.sha256Hex(newA), newA,
                Hashing.sha256Hex(newB), newB);
        SyncInstaller installer = new SyncInstaller(mods, config, data,
                new InstallStateStore(stateDir));

        assertThrows(IOException.class,
                () -> installer.apply(manifest, plan, previous,
                        SyncTestFixtures.downloader(downloads), ProgressListener.NOOP));

        assertArrayEquals(oldA, Files.readAllBytes(mods.resolve("alpha.jar")));
        assertTrue(Files.isDirectory(mods.resolve("beta.jar")));
        assertFalse(Files.exists(data.resolve("staging/server-1")));
        assertFalse(Files.exists(stateDir.resolve("server-1.json")));
        assertTrue(new InstallStateStore(stateDir).load("server-1").files().isEmpty());
    }

    @Test
    void refusesManifestContainingSyncerAndTamperedPlan(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path stateDir = data.resolve("state");
        Path scratch = tempDir.resolve("scratch");
        byte[] jar = jarBytes(scratch, "alpha", "1.0");
        SyncInstaller installer = new SyncInstaller(mods, config, data,
                new InstallStateStore(stateDir));
        InstallState empty = InstallState.empty("server-1");

        SyncManifest byModId = manifest("server-1", "r1", List.of(
                new ModEntry("a.jar", List.of("syncer"), "Syncer", "1.0",
                        Hashing.sha256Hex(jar), jar.length, false)), List.of());
        SyncPlan emptyById = new SyncPlan(byModId, List.of(), 0, 0, 0);
        assertThrows(IOException.class,
                () -> installer.apply(byModId, emptyById, empty,
                        SyncTestFixtures.downloader(Map.of()), ProgressListener.NOOP));

        SyncManifest byName = manifest("server-1", "r1", List.of(
                new ModEntry("syncer-1.0.jar", List.of("syncer"), "Syncer", "1.0",
                        Hashing.sha256Hex(jar), jar.length, false)), List.of());
        SyncPlan emptyByName = new SyncPlan(byName, List.of(), 0, 0, 0);
        assertThrows(IOException.class,
                () -> installer.apply(byName, emptyByName, empty,
                        SyncTestFixtures.downloader(Map.of()), ProgressListener.NOOP));

        SyncManifest manifest = manifest("server-1", "r1", List.of(
                modEntry("a.jar", "alpha", jar, false)), List.of());
        PlannedAction tampered = new PlannedAction(FileKind.MOD, ActionType.INSTALL,
                "mods/a.jar", "f".repeat(64), jar.length, "Mod alpha");
        SyncPlan tamperedPlan = new SyncPlan(manifest, List.of(tampered), jar.length, 1, 0);
        assertThrows(IOException.class,
                () -> installer.apply(manifest, tamperedPlan, empty,
                        SyncTestFixtures.downloader(Map.of()), ProgressListener.NOOP));
        assertFalse(Files.exists(data));
        assertFalse(Files.exists(mods.resolve("a.jar")));
    }

    @Test
    void prunesOldBackupsToLatestTen(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path stateDir = data.resolve("state");
        Path scratch = tempDir.resolve("scratch");
        Path serverBackups = data.resolve("backups/server-1");
        for (int day = 1; day <= 12; day++) {
            Path old = serverBackups.resolve(String.format("202001%02d-000000", day));
            Files.createDirectories(old);
            Files.writeString(old.resolve("marker.txt"), "old");
        }

        byte[] alpha = jarBytes(scratch, "alpha", "1.0");
        SyncManifest manifest = manifest("server-1", "rev-1",
                List.of(modEntry("alpha.jar", "alpha", alpha, false)), List.of());
        InstallState previous = InstallState.empty("server-1");
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);
        SyncInstaller installer = new SyncInstaller(mods, config, data,
                new InstallStateStore(stateDir));

        InstallOutcome outcome = installer.apply(manifest, plan, previous,
                SyncTestFixtures.downloader(Map.of(Hashing.sha256Hex(alpha), alpha)),
                ProgressListener.NOOP);

        List<String> remaining;
        try (Stream<Path> stream = Files.list(serverBackups)) {
            remaining = stream.map(p -> p.getFileName().toString()).sorted().toList();
        }
        assertEquals(10, remaining.size());
        assertTrue(remaining.contains(outcome.backupDir().getFileName().toString()));
        assertFalse(remaining.contains("20200101-000000"));
        assertFalse(remaining.contains("20200102-000000"));
        assertFalse(remaining.contains("20200103-000000"));
        assertTrue(remaining.contains("20200104-000000"));
        assertTrue(remaining.contains("20200112-000000"));
    }

    @Test
    void stateSaveFailureRollsBackFilesAndCleansUp(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path scratch = tempDir.resolve("scratch");

        byte[] oldAlpha = jarBytes(scratch, "alpha", "1.0");
        byte[] newAlpha = jarBytes(scratch, "alpha", "2.0");
        byte[] newBeta = jarBytes(scratch, "beta", "1.0");
        byte[] newConfig = "new-config".getBytes(StandardCharsets.UTF_8);
        write(mods.resolve("alpha.jar"), oldAlpha);

        SyncManifest manifest = manifest("server-1", "rev-2", List.of(
                        modEntry("alpha.jar", "alpha", newAlpha, false),
                        modEntry("beta.jar", "beta", newBeta, false)),
                List.of(configEntry("new.toml", newConfig)));
        InstallState previous = new InstallState(InstallState.FILE_VERSION, "server-1", "rev-1",
                Map.of("mods/alpha.jar", Hashing.sha256Hex(oldAlpha)));
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);

        Path blocker = tempDir.resolve("blocker");
        Files.writeString(blocker, "blocker-content", StandardCharsets.UTF_8);
        Path stateDir = blocker.resolve("state");
        SyncInstaller installer = new SyncInstaller(mods, config, data, new InstallStateStore(stateDir));
        Map<String, byte[]> downloads = Map.of(
                Hashing.sha256Hex(newAlpha), newAlpha,
                Hashing.sha256Hex(newBeta), newBeta,
                Hashing.sha256Hex(newConfig), newConfig);

        assertThrows(IOException.class,
                () -> installer.apply(manifest, plan, previous,
                        SyncTestFixtures.downloader(downloads), ProgressListener.NOOP));

        assertArrayEquals(oldAlpha, Files.readAllBytes(mods.resolve("alpha.jar")));
        assertFalse(Files.exists(mods.resolve("beta.jar")));
        assertFalse(Files.exists(config.resolve("new.toml")));
        assertFalse(Files.exists(data.resolve("staging/server-1")));
        Path serverBackups = data.resolve("backups/server-1");
        if (Files.exists(serverBackups)) {
            try (Stream<Path> stream = Files.list(serverBackups)) {
                assertTrue(stream.findAny().isEmpty());
            }
        }
        assertEquals("blocker-content", Files.readString(blocker, StandardCharsets.UTF_8));
        assertFalse(Files.exists(stateDir));
        assertTrue(new InstallStateStore(stateDir).load("server-1").files().isEmpty());
    }

    @Test
    void stateSaveFailurePreservesBackupWhenRollbackIncomplete(@TempDir Path tempDir) throws Exception {
        assumeTrue(Files.getFileStore(tempDir).supportsFileAttributeView("posix"),
                "POSIX file permissions are not available");
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path scratch = tempDir.resolve("scratch");

        byte[] oldAlpha = jarBytes(scratch, "alpha", "1.0");
        byte[] newAlpha = jarBytes(scratch, "alpha", "2.0");
        write(mods.resolve("alpha.jar"), oldAlpha);
        Set<PosixFilePermission> originalPermissions = Files.getPosixFilePermissions(mods);

        SyncManifest manifest = manifest("server-1", "rev-2",
                List.of(modEntry("alpha.jar", "alpha", newAlpha, false)), List.of());
        InstallState previous = new InstallState(InstallState.FILE_VERSION, "server-1", "rev-1",
                Map.of("mods/alpha.jar", Hashing.sha256Hex(oldAlpha)));
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);

        Path blocker = tempDir.resolve("blocker");
        Files.writeString(blocker, "blocker-content", StandardCharsets.UTF_8);
        Path stateDir = blocker.resolve("state");
        SyncInstaller installer = new SyncInstaller(mods, config, data, new InstallStateStore(stateDir));
        boolean[] madeReadOnly = {false};
        ProgressListener listener = new ProgressListener() {
            @Override
            public void onApply(int completed, int total, String targetPath) {
                try {
                    Files.setPosixFilePermissions(mods, PosixFilePermissions.fromString("r-xr-xr-x"));
                    madeReadOnly[0] = !Files.isWritable(mods);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };

        try {
            IOException error = assertThrows(IOException.class,
                    () -> installer.apply(manifest, plan, previous,
                            SyncTestFixtures.downloader(Map.of(Hashing.sha256Hex(newAlpha), newAlpha)),
                            listener));
            assumeTrue(madeReadOnly[0], "Could not make target directory read-only; skipping rollback failure check");
            assertTrue(error.getMessage().contains("backups preserved"));

            Path serverBackups = data.resolve("backups/server-1");
            List<Path> backupDirs;
            try (Stream<Path> stream = Files.list(serverBackups)) {
                backupDirs = stream.toList();
            }
            assertEquals(1, backupDirs.size());
            assertArrayEquals(oldAlpha, Files.readAllBytes(backupDirs.get(0).resolve("mods/alpha.jar")));
            assertFalse(Files.exists(data.resolve("staging/server-1")));
            assertFalse(Files.exists(stateDir));
        } finally {
            Files.setPosixFilePermissions(mods, originalPermissions);
        }
    }

    @Test
    void removesConflictingTargetsBeforeInstallingCaseOnlyCollision(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path scratch = tempDir.resolve("scratch");

        byte[] oldAlpha = jarBytes(scratch, "alpha", "1.0");
        byte[] newAlpha = jarBytes(scratch, "alpha", "2.0");
        write(mods.resolve("mod.jar"), oldAlpha);

        SyncManifest manifest = manifest("server-1", "rev-2",
                List.of(modEntry("Mod.jar", "alpha", newAlpha, false)), List.of());
        InstallState previous = InstallState.empty("server-1");
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);
        assertEquals(List.of("mods/Mod.jar", "mods/mod.jar"),
                plan.actions().stream().map(PlannedAction::targetPath).toList());
        assertEquals(ActionType.INSTALL, plan.actions().get(0).type());
        assertEquals(ActionType.REMOVE, plan.actions().get(1).type());

        SyncInstaller installer = new SyncInstaller(mods, config, data,
                new InstallStateStore(data.resolve("state")));
        List<String> applyEvents = new ArrayList<>();
        ProgressListener listener = new ProgressListener() {
            @Override
            public void onApply(int completed, int total, String targetPath) {
                applyEvents.add(targetPath);
            }
        };

        installer.apply(manifest, plan, previous,
                SyncTestFixtures.downloader(Map.of(Hashing.sha256Hex(newAlpha), newAlpha)), listener);

        assertEquals(List.of("mods/mod.jar", "mods/Mod.jar"), applyEvents);
        assertArrayEquals(newAlpha, Files.readAllBytes(mods.resolve("Mod.jar")));
    }

    @Test
    void refusesSymlinkedStagingDirectoryAndLeavesOutsideUntouched(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path outside = tempDir.resolve("outside");
        Path scratch = tempDir.resolve("scratch");

        byte[] alpha = jarBytes(scratch, "alpha", "1.0");
        Files.createDirectories(data);
        Path outsideServer = outside.resolve("server-1");
        Files.createDirectories(outsideServer);
        Files.writeString(outsideServer.resolve("keep.txt"), "keep", StandardCharsets.UTF_8);
        try {
            Files.createSymbolicLink(data.resolve("staging"), outside);
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "Symbolic links are not available: " + e);
        }

        SyncManifest manifest = manifest("server-1", "rev-1",
                List.of(modEntry("alpha.jar", "alpha", alpha, false)), List.of());
        InstallState previous = InstallState.empty("server-1");
        SyncPlan plan = SyncPlanner.plan(manifest, mods, config, previous);
        SyncInstaller installer = new SyncInstaller(mods, config, data,
                new InstallStateStore(data.resolve("state")));

        IOException error = assertThrows(IOException.class,
                () -> installer.apply(manifest, plan, previous,
                        SyncTestFixtures.downloader(Map.of(Hashing.sha256Hex(alpha), alpha)),
                        ProgressListener.NOOP));

        assertTrue(error.getMessage().contains("symbolic link"));
        assertEquals("keep", Files.readString(outsideServer.resolve("keep.txt"), StandardCharsets.UTF_8));
        assertTrue(Files.exists(outsideServer.resolve("keep.txt")));
        assertFalse(Files.exists(outsideServer.resolve("mods/alpha.jar")));
        assertFalse(Files.exists(outsideServer.resolve("staging")));
        assertFalse(Files.exists(mods.resolve("alpha.jar")));
        assertFalse(Files.exists(data.resolve("state/server-1.json")));
    }

    @Test
    void repeatedApplyCreatesDistinctBackupDirectories(@TempDir Path tempDir) throws Exception {
        Path game = tempDir.resolve("game");
        Path mods = game.resolve("mods");
        Path config = game.resolve("config");
        Path data = game.resolve("syncer");
        Path stateDir = data.resolve("state");
        Path scratch = tempDir.resolve("scratch");
        byte[] v1 = jarBytes(scratch, "alpha", "1.0");
        byte[] v2 = jarBytes(scratch, "alpha", "2.0");
        SyncInstaller installer = new SyncInstaller(mods, config, data,
                new InstallStateStore(stateDir));

        SyncManifest m1 = manifest("server-1", "r1",
                List.of(modEntry("alpha.jar", "alpha", v1, false)), List.of());
        InstallState s0 = InstallState.empty("server-1");
        SyncPlan p1 = SyncPlanner.plan(m1, mods, config, s0);
        InstallOutcome o1 = installer.apply(m1, p1, s0,
                SyncTestFixtures.downloader(Map.of(Hashing.sha256Hex(v1), v1)),
                ProgressListener.NOOP);

        SyncManifest m2 = manifest("server-1", "r2",
                List.of(modEntry("alpha.jar", "alpha", v2, false)), List.of());
        SyncPlan p2 = SyncPlanner.plan(m2, mods, config, o1.state());
        InstallOutcome o2 = installer.apply(m2, p2, o1.state(),
                SyncTestFixtures.downloader(Map.of(Hashing.sha256Hex(v2), v2)),
                ProgressListener.NOOP);

        assertNotEquals(o1.backupDir(), o2.backupDir());
        assertTrue(Files.isDirectory(o1.backupDir()));
        assertTrue(Files.isDirectory(o2.backupDir()));
    }
}
