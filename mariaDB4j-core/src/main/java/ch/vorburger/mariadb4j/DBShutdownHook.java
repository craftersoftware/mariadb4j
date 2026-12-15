/*
 * #%L
 * MariaDB4j
 * %%
 * Copyright (C) 2012 - 2021 Michael Vorburger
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

import ch.vorburger.exec.ManagedProcess;
import ch.vorburger.exec.ManagedProcessException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * During shutdown, the classloader doesn't provide access to the majority of the classes. As such,
 * we put all the code required for the shutdown in a single class and don't use any external
 * library code.
 *
 * <p>For the same reason this class implements {@code FileVisitor}. Normally we would use an
 * additional class for that (anonymous or (static) inner), but the classloader doesn't find that
 * class.
 *
 * <p>Everything outside the {@link #run()} method is a partial copy from {@link
 * org.apache.commons.io.FileUtils} implementation to delete files.
 *
 * <p>See <a href="https://github.com/MariaDB4j/MariaDB4j/issues/488">Issue #488</a>.
 */
class DBShutdownHook extends Thread implements FileVisitor<Path> {

    private static final Logger logger = LoggerFactory.getLogger(DB.class);

    private final DB db;
    private final Supplier<ManagedProcess> mysqldProcessSupplier;
    private final Supplier<File> dataDirSupplier;
    private final Supplier<File> baseDirSupplier;
    private final Supplier<File> tmpDirSupplier;
    private final DBConfiguration configuration;
    private final LinkOption[] linkOptions = {LinkOption.NOFOLLOW_LINKS};
    private final Object dataDirFileKey;
    private final Object baseDirFileKey;
    private final Object tmpDirFileKey;

    /**
     * Constructor.
     *
     * @param threadName a {@link java.lang.String} object
     * @param db a {@link ch.vorburger.mariadb4j.DB} object
     * @param mysqldProcessSupplier a {@link java.util.function.Supplier} object
     * @param baseDirSupplier a {@link java.util.function.Supplier} object
     * @param tmpDirSupplier a {@link java.util.function.Supplier} object
     * @param dataDirSupplier a {@link java.util.function.Supplier} object
     * @param configuration a {@link ch.vorburger.mariadb4j.DBConfiguration} object
     */
    public DBShutdownHook(
            String threadName,
            DB db,
            Supplier<ManagedProcess> mysqldProcessSupplier,
            Supplier<File> baseDirSupplier,
            Supplier<File> tmpDirSupplier,
            Supplier<File> dataDirSupplier,
            DBConfiguration configuration) {
        super(threadName);
        this.db = db;
        this.mysqldProcessSupplier = mysqldProcessSupplier;
        this.baseDirSupplier = baseDirSupplier;
        this.dataDirSupplier = dataDirSupplier;
        this.tmpDirSupplier = tmpDirSupplier;
        this.configuration = configuration;
        this.dataDirFileKey = fileKeyOf(dataDirSupplier.get());
        this.baseDirFileKey = fileKeyOf(baseDirSupplier.get());
        this.tmpDirFileKey = fileKeyOf(tmpDirSupplier.get());
    }

    private static Object fileKeyOf(File file) {
        if (file == null) {
            return null;
        }
        try {
            BasicFileAttributes attributes =
                    Files.readAttributes(
                            file.getAbsoluteFile().toPath(),
                            BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
            return attributes.isDirectory() ? attributes.fileKey() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private boolean deleteQuietly(File file, Object expectedFileKey) {
        if (file == null) {
            return false;
        }
        Path path = file.getAbsoluteFile().toPath().normalize();
        Path parent = path.getParent();
        Path name = path.getFileName();
        if (parent == null || name == null) {
            return false;
        }
        try (DirectoryStream<Path> parentStream = Files.newDirectoryStream(parent)) {
            if (parentStream instanceof SecureDirectoryStream) {
                return deleteSecurely(
                        (SecureDirectoryStream<Path>) parentStream, name, expectedFileKey);
            }
        } catch (Exception e) {
            logger.warn("cleanupOnExit() ShutdownHook could not delete {}", path, e);
            return false;
        }
        return deleteWithoutSecureDirectoryStream(path);
    }

    /**
     * Opens the directory through its parent without following a symlink at its final name,
     * verifies it is the directory recorded when this hook was created, and then deletes its
     * content relative to that open directory, so no symlink is ever followed.
     */
    private boolean deleteSecurely(
            SecureDirectoryStream<Path> parentStream, Path name, Object expectedFileKey)
            throws IOException {
        if (expectedFileKey == null) {
            logger.warn(
                    "cleanupOnExit() ShutdownHook not deleting {}, it was not a directory when"
                            + " the hook was registered",
                    name);
            return false;
        }
        try (SecureDirectoryStream<Path> directory =
                parentStream.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
            Object actualFileKey =
                    directory
                            .getFileAttributeView(BasicFileAttributeView.class)
                            .readAttributes()
                            .fileKey();
            if (!expectedFileKey.equals(actualFileKey)) {
                logger.warn(
                        "cleanupOnExit() ShutdownHook not deleting {}, it was replaced since the"
                                + " hook was registered",
                        name);
                return false;
            }
            cleanSecurely(directory);
        }
        parentStream.deleteDirectory(name);
        return true;
    }

    private void cleanSecurely(SecureDirectoryStream<Path> directory) throws IOException {
        List<Path> names = new ArrayList<>();
        for (Path entry : directory) {
            names.add(entry.getFileName());
        }
        for (Path name : names) {
            BasicFileAttributes attributes =
                    directory
                            .getFileAttributeView(
                                    name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                            .readAttributes();
            if (attributes.isDirectory()) {
                try (SecureDirectoryStream<Path> child =
                        directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
                    cleanSecurely(child);
                }
                directory.deleteDirectory(name);
            } else {
                directory.deleteFile(name);
            }
        }
    }

    private boolean deleteWithoutSecureDirectoryStream(Path path) {
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, linkOptions)) {
            return false;
        }
        try {
            Files.walkFileTree(path, this);
        } catch (Exception ignore) {
            // Quiet.
        }
        return !Files.exists(path, linkOptions);
    }

    private void setWritable(Path path) throws IOException {
        DosFileAttributeView fileAttributeView =
                Files.getFileAttributeView(path, DosFileAttributeView.class, linkOptions);
        if (fileAttributeView != null) {
            fileAttributeView.setReadOnly(false);
        }
    }

    private boolean isEmptyDirectory(Path directory) throws IOException {
        try (DirectoryStream<Path> directoryStream = Files.newDirectoryStream(directory)) {
            return !directoryStream.iterator().hasNext();
        }
    }

    /** {@inheritDoc} */
    @Override
    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
            throws IOException {
        return FileVisitResult.CONTINUE;
    }

    /** {@inheritDoc} */
    @Override
    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
        if (!attrs.isSymbolicLink() && !attrs.isOther()) {
            setWritable(file);
        }
        try {
            Files.delete(file);
        } catch (NoSuchFileException ignore) {
            // Ignore.
        }
        return FileVisitResult.CONTINUE;
    }

    /** {@inheritDoc} */
    @Override
    public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
        Objects.requireNonNull(file);
        throw exc;
    }

    /** {@inheritDoc} */
    @Override
    public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
        if (isEmptyDirectory(dir)) {
            Files.deleteIfExists(dir);
        }
        Objects.requireNonNull(dir);
        if (exc != null) {
            throw exc;
        }
        return FileVisitResult.CONTINUE;
    }

    /** {@inheritDoc} */
    @Override
    public void run() {
        ManagedProcess mysqldProcess = mysqldProcessSupplier.get();
        // ManagedProcess DestroyOnShutdown ProcessDestroyer does
        // something similar, but it shouldn't hurt to better be save
        // than sorry and do it again ourselves here as well.
        try {
            // Shut up and don't log if it was already stop() before
            if (mysqldProcess != null && mysqldProcess.isAlive()) {
                logger.info("cleanupOnExit() ShutdownHook now stopping database");
                db.stop();
            }
        } catch (ManagedProcessException e) {
            logger.warn(
                    "cleanupOnExit() ShutdownHook: An error occurred while stopping the database",
                    e);
        }

        File dataDir = dataDirSupplier.get();
        if (dataDir.exists()
                && configuration.isDeletingTemporaryBaseAndDataDirsOnShutdown()
                && Util.isTemporaryDirectory(dataDir.getAbsoluteFile())) {
            logger.info(
                    "cleanupOnExit() ShutdownHook quietly deleting temporary DB data directory: "
                            + dataDir);
            deleteQuietly(dataDir, dataDirFileKey);
        }
        File baseDir = baseDirSupplier.get();
        if (baseDir.exists()
                && configuration.isDeletingTemporaryBaseAndDataDirsOnShutdown()
                && Util.isTemporaryDirectory(baseDir.getAbsoluteFile())) {
            logger.info(
                    "cleanupOnExit() ShutdownHook quietly deleting temporary DB base directory: "
                            + baseDir);
            deleteQuietly(baseDir, baseDirFileKey);
        }
        File tmpDir = tmpDirSupplier.get();
        if (tmpDir.exists() && Util.isTemporaryDirectory(tmpDir.getAbsoluteFile())) {
            logger.info(
                    "cleanupOnExit() ShutdownHook quietly deleting temporary DB tmp directory: "
                            + tmpDir);
            deleteQuietly(tmpDir, tmpDirFileKey);
        }
    }
}
