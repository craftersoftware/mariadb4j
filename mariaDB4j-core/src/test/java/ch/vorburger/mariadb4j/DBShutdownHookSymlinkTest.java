/*
 * #%L
 * MariaDB4j
 * %%
 * Copyright (C) 2014 Michael Vorburger
 * %%
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 * #L%
 */
package ch.vorburger.mariadb4j;

import static com.google.common.truth.Truth.assertThat;

import static org.junit.jupiter.api.Assertions.assertAll;

import static java.nio.file.attribute.PosixFilePermission.OWNER_WRITE;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

/**
 * Shutdown cleanup must not follow a symlink planted in a temporary base, data, or tmp directory
 * onto a file the database process is allowed to change.
 */
public class DBShutdownHookSymlinkTest {

    private static final String VICTIM_TEXT = "database-user-owned-file";

    @TempDir Path scratch;

    @Test
    public void fileSymlinkInBaseDataAndTmpDoesNotChangeTarget() throws IOException {
        Path baseDir = directory("base");
        Path dataDir = directory("data");
        Path tmpDir = directory("tmp");
        Path baseTarget = victim("base-target");
        Path dataTarget = victim("data-target");
        Path tmpTarget = victim("tmp-target");
        Path nestedTarget = victim("nested-target");

        Files.createSymbolicLink(baseDir.resolve("planted"), baseTarget);
        Files.createSymbolicLink(dataDir.resolve("planted"), dataTarget);
        Files.createSymbolicLink(tmpDir.resolve("planted"), tmpTarget);
        Path nested = Files.createDirectory(baseDir.resolve("nested"));
        Files.createSymbolicLink(nested.resolve("planted"), nestedTarget);

        Set<PosixFilePermission> baseBefore = permissions(baseTarget);
        Set<PosixFilePermission> dataBefore = permissions(dataTarget);
        Set<PosixFilePermission> tmpBefore = permissions(tmpTarget);
        Set<PosixFilePermission> nestedBefore = permissions(nestedTarget);

        runCleanup(baseDir, dataDir, tmpDir, true);

        assertUntouched(baseTarget, baseBefore);
        assertUntouched(dataTarget, dataBefore);
        assertUntouched(tmpTarget, tmpBefore);
        assertUntouched(nestedTarget, nestedBefore);
    }

    @Test
    public void directorySymlinkDoesNotChangeOrRemoveTargetTree() throws IOException {
        Path baseDir = directory("base");
        Path dataDir = directory("data");
        Path tmpDir = directory("tmp");
        Path outsideDir = directory("outside");
        Path outsideFile = outsideDir.resolve("keep");
        Files.writeString(outsideFile, VICTIM_TEXT);
        Set<PosixFilePermission> dirBefore = permissions(outsideDir);
        Set<PosixFilePermission> fileBefore = permissions(outsideFile);

        Files.createSymbolicLink(baseDir.resolve("dir-link"), outsideDir);

        runCleanup(baseDir, dataDir, tmpDir, true);

        assertThat(Files.exists(outsideFile)).isTrue();
        assertThat(Files.readString(outsideFile)).isEqualTo(VICTIM_TEXT);
        assertThat(permissions(outsideFile)).isEqualTo(fileBefore);
        assertThat(permissions(outsideDir)).isEqualTo(dirBefore);
        assertThat(permissions(outsideDir)).contains(OWNER_WRITE);
    }

    @Test
    public void temporaryDirectoryThatIsItselfASymlinkDoesNotChangeTarget() throws IOException {
        Path baseOutside = directory("base-outside");
        Path dataOutside = directory("data-outside");
        Path tmpOutside = directory("tmp-outside");
        Path baseFile = fileIn(baseOutside, "base-keep");
        Path dataFile = fileIn(dataOutside, "data-keep");
        Path tmpFile = fileIn(tmpOutside, "tmp-keep");
        Path linkParent = directory("links");
        Path baseLink = linkParent.resolve("base");
        Path dataLink = linkParent.resolve("data");
        Path tmpLink = linkParent.resolve("tmp");
        Files.createSymbolicLink(baseLink, baseOutside);
        Files.createSymbolicLink(dataLink, dataOutside);
        Files.createSymbolicLink(tmpLink, tmpOutside);
        Set<PosixFilePermission> baseDirBefore = permissions(baseOutside);
        Set<PosixFilePermission> dataDirBefore = permissions(dataOutside);
        Set<PosixFilePermission> tmpDirBefore = permissions(tmpOutside);
        Set<PosixFilePermission> baseFileBefore = permissions(baseFile);
        Set<PosixFilePermission> dataFileBefore = permissions(dataFile);
        Set<PosixFilePermission> tmpFileBefore = permissions(tmpFile);

        runCleanup(baseLink, dataLink, tmpLink, true);

        assertAll(
                () -> assertUntouched(baseFile, baseFileBefore),
                () -> assertUntouched(dataFile, dataFileBefore),
                () -> assertUntouched(tmpFile, tmpFileBefore),
                () -> assertThat(permissions(baseOutside)).isEqualTo(baseDirBefore),
                () -> assertThat(permissions(dataOutside)).isEqualTo(dataDirBefore),
                () -> assertThat(permissions(tmpOutside)).isEqualTo(tmpDirBefore));
    }

    @Test
    public void tmpInteriorSymlinkDoesNotChangeTargetWhenBaseAndDataDeletionIsDisabled()
            throws IOException {
        Path baseDir = directory("base");
        Path dataDir = directory("data");
        Path tmpDir = directory("tmp");
        Path target = victim("tmp-only-target");
        Files.createSymbolicLink(tmpDir.resolve("planted"), target);
        Set<PosixFilePermission> before = permissions(target);

        runCleanup(baseDir, dataDir, tmpDir, false);

        assertUntouched(target, before);
    }

    @Test
    public void tmpDirectorySymlinkDoesNotChangeTargetWhenBaseAndDataDeletionIsDisabled()
            throws IOException {
        Path baseDir = directory("base");
        Path dataDir = directory("data");
        Path outside = directory("tmp-outside");
        Path kept = fileIn(outside, "keep");
        Path linkParent = directory("links");
        Path tmpLink = linkParent.resolve("tmp");
        Files.createSymbolicLink(tmpLink, outside);
        Set<PosixFilePermission> before = permissions(kept);

        runCleanup(baseDir, dataDir, tmpLink, false);

        assertUntouched(kept, before);
    }

    private void runCleanup(Path baseDir, Path dataDir, Path tmpDir, boolean deleteBaseAndData) {
        DBConfiguration configuration =
                DBConfigurationBuilder.newBuilder()
                        .setPort(1)
                        .setBaseDir(baseDir.toFile())
                        .setDataDir(dataDir.toFile())
                        .setTmpDir(tmpDir.toString())
                        .setDeletingTemporaryBaseAndDataDirsOnShutdown(deleteBaseAndData)
                        .build();
        DBShutdownHook hook =
                new DBShutdownHook(
                        "symlink-cleanup-test",
                        new DB(configuration),
                        () -> null,
                        () -> baseDir.toFile(),
                        () -> tmpDir.toFile(),
                        () -> dataDir.toFile(),
                        configuration);
        hook.start();
        try {
            hook.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("shutdown hook did not finish", e);
        }
    }

    private Path directory(String name) throws IOException {
        return Files.createDirectory(scratch.resolve(name));
    }

    private Path victim(String name) throws IOException {
        return fileIn(scratch, name);
    }

    private Path fileIn(Path directory, String name) throws IOException {
        Path path = directory.resolve(name);
        Files.writeString(path, VICTIM_TEXT);
        assertThat(permissions(path)).contains(OWNER_WRITE);
        return path;
    }

    private static Set<PosixFilePermission> permissions(Path path) throws IOException {
        return Files.getPosixFilePermissions(path);
    }

    private static void assertUntouched(Path target, Set<PosixFilePermission> before)
            throws IOException {
        assertThat(Files.exists(target)).isTrue();
        assertThat(Files.readString(target)).isEqualTo(VICTIM_TEXT);
        assertThat(permissions(target)).isEqualTo(before);
        assertThat(permissions(target)).contains(OWNER_WRITE);
    }
}
