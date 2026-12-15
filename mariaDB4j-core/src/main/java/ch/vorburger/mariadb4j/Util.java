/*
 * #%L
 * MariaDB4j
 * %%
 * Copyright (C) 2012 - 2018 Michael Vorburger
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

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.SystemUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.util.Set;
import java.util.UUID;

/**
 * File utilities.
 *
 * @author Michael Vorburger
 * @author Michael Seaton
 */
public class Util {

    private static final Logger logger = LoggerFactory.getLogger(Util.class);

    private static volatile UserPrincipal currentUser;

    private Util() {}

    /**
     * Create a new, uniquely named directory directly inside the system temporary directory. On
     * POSIX file systems it is only accessible by the current user.
     *
     * @param prefix prefix of the directory name
     * @return the newly created directory
     */
    public static File createPrivateTemporaryDirectory(String prefix) {
        try {
            return Files.createTempDirectory(Path.of(SystemUtils.JAVA_IO_TMPDIR), prefix).toFile();
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to create a temporary directory", e);
        }
    }

    /**
     * Retrieve the directory located at the given path. Checks that path indeed is a reabable
     * directory. If this does not exist, create it (and log having done so). On POSIX file systems,
     * the directory must be owned by the current user and not be writable by others.
     *
     * @param dir directory(ies, can include parent directories) names, as forward slash ('/')
     *     separated String
     * @return safe File object representing that path name
     * @throws java.lang.IllegalArgumentException If it is not a directory, or it is not readable,
     *     or it is owned by or writable by another user
     */
    public static File getDirectory(File dir) {
        boolean log = false;
        if (!dir.exists()) {
            log = true;
            try {
                FileUtils.forceMkdir(dir);
            } catch (IOException e) {
                throw new IllegalArgumentException(
                        "Unable to create new directory at path: " + dir, e);
            }
        }
        String absPath = dir.getAbsolutePath();
        if (absPath.trim().length() == 0) {
            throw new IllegalArgumentException(dir + " is empty");
        }
        if (!dir.isDirectory()) {
            throw new IllegalArgumentException(dir + " is not a directory");
        }
        if (!dir.canRead()) {
            throw new IllegalArgumentException(dir + " is not a readable directory");
        }
        requirePrivateToCurrentUser(dir);
        if (log) {
            logger.info("Created directory: " + absPath);
        }
        return dir;
    }

    private static void requirePrivateToCurrentUser(File dir) {
        try {
            PosixFileAttributes attributes = readPosixAttributes(dir.toPath());
            if (attributes == null) {
                return;
            }
            if (!attributes.owner().equals(currentUser())) {
                throw new IllegalArgumentException(
                        dir + " is owned by " + attributes.owner() + ", not the current user");
            }
            if (attributes.permissions().contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new IllegalArgumentException(dir + " is writable by other users");
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Unable to check the owner of " + dir, e);
        }
    }

    private static PosixFileAttributes readPosixAttributes(Path path, LinkOption... options)
            throws IOException {
        PosixFileAttributeView view =
                Files.getFileAttributeView(path, PosixFileAttributeView.class, options);
        return view == null ? null : view.readAttributes();
    }

    private static UserPrincipal currentUser() throws IOException {
        UserPrincipal user = currentUser;
        if (user == null) {
            Path probe = Files.createTempFile("MariaDB4j-owner-", ".tmp");
            try {
                user = Files.getOwner(probe);
            } finally {
                Files.deleteIfExists(probe);
            }
            currentUser = user;
        }
        return user;
    }

    /**
     * Check for temporary directory name.
     *
     * @param directory directory name
     * @return true if the passed directory name starts with the system temporary directory name.
     */
    public static boolean isTemporaryDirectory(File directory) {
        return directory != null
                && directory.getAbsolutePath().startsWith(SystemUtils.JAVA_IO_TMPDIR);
    }

    public static void forceExecutable(File executableFile) throws IOException {
        if (executableFile.exists()) {
            if (!executableFile.canExecute()) {
                boolean succeeded = executableFile.setExecutable(true);
                if (!succeeded) {
                    throw new IOException(
                            "Failed to do chmod +x "
                                    + executableFile.toString()
                                    + " using java.io.File.setExecutable, which will be a problem on *NIX...");
                }
                logger.info("chmod +x {} (using java.io.File.setExecutable)", executableFile);
            }
        } else {
            logger.info("chmod +x requested on non-existing file: {}", executableFile);
        }
    }

    /**
     * Extract files from a package on the classpath into a directory.
     *
     * @param packagePath e.g. "com/stuff" (always forward slash not backslash, never dot)
     * @param toDir directory to extract to
     * @return int the number of files copied
     * @throws java.io.IOException if something goes wrong, including if nothing was found on
     *     classpath
     */
    public static int extractFromClasspathToFile(String packagePath, File toDir)
            throws IOException {
        String locationPattern = "classpath*:" + packagePath + "/**";
        ResourcePatternResolver resourcePatternResolver = new PathMatchingResourcePatternResolver();
        Resource[] resources = resourcePatternResolver.getResources(locationPattern);
        if (resources.length == 0) {
            throw new IOException("Nothing found at " + locationPattern);
        }
        int counter = 0;
        for (Resource resource : resources) {
            if (resource.isReadable()) { // Skip hidden or system files
                final URL url = resource.getURL();
                String path = url.toString();
                if (!path.endsWith("/")) { // Skip directories
                    int p = path.lastIndexOf(packagePath) + packagePath.length();
                    path = path.substring(p);
                    final File targetFile = new File(toDir, path);
                    if (!isTrustedCopy(url, targetFile.toPath())) {
                        tryN(5, 500, () -> replaceFromURL(url, targetFile.toPath()));
                        counter++;
                    }
                }
            }
        }
        if (counter > 0) {
            Object[] info = {counter, locationPattern, toDir};
            logger.info("Unpacked {} files from {} to {}", info);
        }
        return counter;
    }

    /**
     * An existing file is only kept if nobody but the current user could have written it and its
     * content is identical to the packaged one; anything else (including a file of the same length
     * planted by another user) gets replaced.
     */
    private static boolean isTrustedCopy(URL url, Path target) throws IOException {
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        PosixFileAttributes attributes = readPosixAttributes(target, LinkOption.NOFOLLOW_LINKS);
        if (attributes != null) {
            Set<PosixFilePermission> permissions = attributes.permissions();
            if (!attributes.owner().equals(currentUser())
                    || permissions.contains(PosixFilePermission.GROUP_WRITE)
                    || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                return false;
            }
        }
        try (InputStream packaged = url.openStream();
                InputStream existing = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) {
            return IOUtils.contentEquals(packaged, existing);
        }
    }

    /**
     * Writes to a new file next to the target and renames it over the target, so that whatever was
     * at the target path before (file or symbolic link) is replaced, never written through.
     */
    private static void replaceFromURL(URL url, Path target) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path temp = parent.resolve("." + target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (InputStream in = url.openStream()) {
                Files.copy(in, temp);
            }
            try {
                Files.move(
                        temp,
                        target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @SuppressWarnings("null")
    private static void tryN(int n, long msToWait, Procedure<IOException> procedure)
            throws IOException {
        IOException lastIOException = null;
        int numAttempts = 0;
        while (numAttempts++ < n) {
            try {
                procedure.apply();
                return;
            } catch (IOException e) {
                lastIOException = e;
                logger.warn(
                        "Failure {} of {}, retrying again in {}ms", numAttempts, n, msToWait, e);
                try {
                    Thread.sleep(msToWait);
                } catch (InterruptedException interruptedException) {
                    // Ignore
                }
            }
        }
        throw lastIOException;
    }

    private interface Procedure<E extends Throwable> {

        void apply() throws E;
    }
}
