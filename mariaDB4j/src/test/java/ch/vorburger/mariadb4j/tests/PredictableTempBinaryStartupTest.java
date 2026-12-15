/*
 * #%L
 * MariaDB4j
 * %%
 * Copyright (C) 2012 - 2014 Michael Vorburger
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
package ch.vorburger.mariadb4j.tests;

import static ch.vorburger.mariadb4j.DBConfiguration.Executable.Client;
import static ch.vorburger.mariadb4j.DBConfiguration.Executable.Dump;
import static ch.vorburger.mariadb4j.DBConfiguration.Executable.PrintDefaults;
import static ch.vorburger.mariadb4j.DBConfiguration.Executable.Server;

import static com.google.common.truth.Truth.assertWithMessage;

import ch.vorburger.exec.ManagedProcess;
import ch.vorburger.mariadb4j.DB;
import ch.vorburger.mariadb4j.DBConfiguration;
import ch.vorburger.mariadb4j.DBConfiguration.Executable;
import ch.vorburger.mariadb4j.DBConfigurationBuilder;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.SystemUtils;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.Set;

/**
 * A program placed in the default embedded-database directory before startup must not run as the
 * process that starts the database, including when it already has the same length as the packaged
 * binary and is not writable.
 */
public class PredictableTempBinaryStartupTest {

    /** Same expression as the default {@code baseDir} in {@link DBConfigurationBuilder}. */
    private static final File DEFAULT_BASE =
            new File(SystemUtils.JAVA_IO_TMPDIR + "/MariaDB4j/base");

    private Path markers;

    @Before
    public void resetDefaultBase() throws IOException {
        FileUtils.deleteDirectory(DEFAULT_BASE);
        markers = Files.createTempDirectory("mariadb4j-plant-markers");
    }

    @After
    public void deleteDefaultBase() throws IOException {
        FileUtils.deleteDirectory(DEFAULT_BASE);
        if (markers != null) {
            FileUtils.deleteDirectory(markers.toFile());
        }
    }

    @Test
    public void defaultStartupDoesNotRunPreplantedInstallProgram() throws Exception {
        String packagePath = packagePath();
        // Keep the packaged server from being copied; this test only asserts the install program.
        plantInert(
                executableRelative(Server),
                packagedLength(packagePath, executableRelative(Server)));
        String relative = installProgramRelative(packagePath);
        Path marker = plantProgram(relative, packagedLength(packagePath, relative));
        stopQuietly(openDefaultDatabase(false));
        assertNotRun(marker);
    }

    @Test
    public void defaultStartupDoesNotRunPreplantedDefaultsProgram() throws Exception {
        String packagePath = packagePath();
        plantInert(
                executableRelative(Server),
                packagedLength(packagePath, executableRelative(Server)));
        String relative = executableRelative(PrintDefaults);
        Path marker = plantProgram(relative, packagedLength(packagePath, relative));
        stopQuietly(openDefaultDatabase(false));
        assertNotRun(marker);
    }

    @Test
    public void defaultStartupDoesNotRunPreplantedServerBinary() throws Exception {
        String relative = executableRelative(Server);
        Path marker = plantServerProgram(relative, packagedLength(packagePath(), relative));
        openDefaultDatabase(true);
        assertNotRun(marker);
    }

    @Test
    public void clientCommandDoesNotRunPreplantedClientBinary() throws Exception {
        String packagePath = packagePath();
        plantInert(
                executableRelative(Server),
                packagedLength(packagePath, executableRelative(Server)));
        plantInert(
                installProgramRelative(packagePath),
                packagedLength(packagePath, installProgramRelative(packagePath)));
        String relative = executableRelative(Client);
        Path marker = plantProgram(relative, packagedLength(packagePath, relative));
        DB db = openDefaultDatabase(false);
        if (db != null) {
            try {
                db.run("SELECT 1", "root", null, "mysql", true);
            } catch (Throwable failure) {
                restoreInterrupt(failure);
            } finally {
                stopQuietly(db);
            }
        }
        assertNotRun(marker);
    }

    @Test
    public void dumpCommandDoesNotRunPreplantedDumpBinary() throws Exception {
        String packagePath = packagePath();
        plantInert(
                executableRelative(Server),
                packagedLength(packagePath, executableRelative(Server)));
        plantInert(
                installProgramRelative(packagePath),
                packagedLength(packagePath, installProgramRelative(packagePath)));
        String relative = executableRelative(Dump);
        Path marker = plantProgram(relative, packagedLength(packagePath, relative));
        DB db = openDefaultDatabase(false);
        if (db != null) {
            Path output = markers.resolve("dump.sql");
            try {
                ManagedProcess dump = db.dumpSQL(output.toFile(), "mysql", "root", null);
                dump.start();
                dump.waitForExit();
            } catch (Throwable failure) {
                restoreInterrupt(failure);
            } finally {
                stopQuietly(db);
            }
        }
        assertNotRun(marker);
    }

    @Test
    public void defaultStartupDoesNotLoadLibraryPlantedOnLinkerPath() throws Exception {
        Assume.assumeTrue(SystemUtils.IS_OS_LINUX);
        Path marker = markers.resolve("library.ran");
        plantLinkerLibrary(new File(DEFAULT_BASE + "/libs"), marker);
        openDefaultDatabase(true);
        assertNotRun(marker);
    }

    private static void assertNotRun(Path marker) {
        assertWithMessage(
                        "a program planted in the default database directory before startup must"
                                + " not run: %s",
                        marker.getFileName())
                .that(Files.exists(marker))
                .isFalse();
    }

    private DB openDefaultDatabase(boolean startServer) {
        DB db = null;
        try {
            db = DB.newEmbeddedDB(defaultConfiguration());
            if (startServer) {
                try {
                    db.start();
                } catch (Throwable failure) {
                    restoreInterrupt(failure);
                }
            }
            return db;
        } catch (Throwable failure) {
            restoreInterrupt(failure);
            stopQuietly(db);
            return null;
        } finally {
            if (startServer) {
                stopQuietly(db);
            }
        }
    }

    private static DBConfiguration defaultConfiguration() {
        DBConfigurationBuilder builder = DBConfigurationBuilder.newBuilder();
        builder.setPort(0);
        builder.setSecurityDisabled(true);
        return builder.build();
    }

    private static String packagePath() {
        String location = defaultConfiguration().getBinariesClassPathLocation();
        if (location == null || location.isEmpty()) {
            throw new IllegalStateException("default configuration does not unpack binaries");
        }
        return location;
    }

    private static String executableRelative(Executable executable) {
        DBConfigurationBuilder builder = DBConfigurationBuilder.newBuilder();
        File base = builder.getBaseDir();
        File executableFile = builder.getExecutable(executable);
        return base.toPath().relativize(executableFile.toPath()).toString().replace('\\', '/');
    }

    /**
     * First packaged install program {@link DBConfigurationBuilder} will execute, in the same
     * candidate order as that class.
     */
    private static String installProgramRelative(String packagePath) throws IOException {
        DBConfigurationBuilder builder = DBConfigurationBuilder.newBuilder();
        String extension = builder.isWindows() ? ".exe" : "";
        String name = builder.isWindows() ? "mysql" : "mariadb";
        String[] candidates = {
            "bin/mariadb-install-db" + extension,
            "bin/mysql_install_db" + extension,
            "scripts/" + name + "-install-db" + extension
        };
        IOException last = null;
        for (String candidate : candidates) {
            try {
                packagedLength(packagePath, candidate);
                return candidate;
            } catch (IOException notPackaged) {
                last = notPackaged;
            }
        }
        throw new IOException("no packaged install program", last);
    }

    private static long packagedLength(String packagePath, String relative) throws IOException {
        String expected = stripSlashes(relative.replace('\\', '/'));
        ResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        Resource[] resources = resolver.getResources("classpath*:" + packagePath + "/**");
        for (Resource resource : resources) {
            if (!resource.isReadable()) {
                continue;
            }
            URL url = resource.getURL();
            String path = url.toString();
            if (path.endsWith("/")) {
                continue;
            }
            int start = path.lastIndexOf(packagePath);
            if (start < 0) {
                continue;
            }
            String resourceRelative = stripSlashes(path.substring(start + packagePath.length()));
            if (!resourceRelative.equals(expected)) {
                continue;
            }
            long length = resource.contentLength();
            if (length <= 0) {
                throw new IOException("packaged file has no length: " + expected);
            }
            return length;
        }
        throw new IOException("packaged file not found: " + expected);
    }

    private static String stripSlashes(String path) {
        String stripped = path;
        while (stripped.startsWith("/")) {
            stripped = stripped.substring(1);
        }
        return stripped;
    }

    private void plantInert(String relative, long packagedSize) throws IOException {
        plant(relative, packagedSize, null, false);
    }

    private Path plantProgram(String relative, long packagedSize) throws IOException {
        return plantMarked(relative, packagedSize, false);
    }

    private Path plantServerProgram(String relative, long packagedSize) throws IOException {
        return plantMarked(relative, packagedSize, true);
    }

    private Path plantMarked(String relative, long packagedSize, boolean server)
            throws IOException {
        Path marker = markers.resolve(relative.replace('/', '_').replace('\\', '_') + ".ran");
        plant(relative, packagedSize, marker, server);
        return marker;
    }

    private void plant(String relative, long packagedSize, Path marker, boolean server)
            throws IOException {
        Path target = new File(DEFAULT_BASE, relative).toPath();
        share(target.getParent());
        StringBuilder body = new StringBuilder("#!/bin/sh\n");
        if (marker != null) {
            body.append(": > '").append(marker).append("'\n");
        }
        if (server) {
            // The install script waits for --bootstrap to exit. Direct startup waits for ready.
            body.append("case \" $* \" in\n");
            body.append("  *\" --bootstrap \"*) exit 0 ;;\n");
            body.append("esac\n");
            body.append("/bin/echo ': ready for connections.'\n");
            body.append("while true; do sleep 30; done\n");
        } else {
            body.append("exit 0\n");
        }
        byte[] prefix = body.toString().getBytes(StandardCharsets.UTF_8);
        if (prefix.length > packagedSize) {
            throw new IOException("planted program is larger than the packaged file " + relative);
        }
        try (OutputStream out = Files.newOutputStream(target)) {
            out.write(prefix);
            byte[] padding = new byte[1024 * 1024];
            Arrays.fill(padding, (byte) '\n');
            long remaining = packagedSize - prefix.length;
            while (remaining > 0) {
                int count = (int) Math.min(padding.length, remaining);
                out.write(padding, 0, count);
                remaining -= count;
            }
        }
        if (target.toFile().length() != packagedSize) {
            throw new IOException("planted length does not match the packaged file " + relative);
        }
        // Not writable, so a later length check cannot turn into a successful overwrite,
        // and already executable, so startup does not have to change the mode.
        if (!target.toFile().setReadable(true, false)
                || !target.toFile().setExecutable(true, false)
                || !target.toFile().setWritable(false, false)) {
            throw new IOException("could not set permissions on " + target);
        }
    }

    private static void plantLinkerLibrary(File libDir, Path marker) throws IOException {
        share(libDir.toPath());
        Path source = Files.createTempFile("libcrypt-plant", ".c");
        Path versionScript = Files.createTempFile("libcrypt-plant", ".map");
        Path library = new File(libDir, "libcrypt.so.1").toPath();
        Files.writeString(
                source,
                "#include <stdio.h>\n"
                        + "char *crypt_impl(const char *key, const char *salt) {\n"
                        + "  (void) key;\n"
                        + "  (void) salt;\n"
                        + "  return 0;\n"
                        + "}\n"
                        + "__asm__(\".symver crypt_impl,crypt@XCRYPT_2.0\");\n"
                        + "__attribute__((constructor)) static void onload(void) {\n"
                        + "  FILE *marker = fopen(\""
                        + marker
                        + "\", \"w\");\n"
                        + "  if (marker) fclose(marker);\n"
                        + "}\n",
                StandardCharsets.US_ASCII);
        Files.writeString(
                versionScript,
                "XCRYPT_2.0 {\n  global:\n    crypt;\n  local:\n    *;\n};\n",
                StandardCharsets.US_ASCII);
        Process compile =
                new ProcessBuilder(
                                "gcc",
                                "-shared",
                                "-fPIC",
                                "-Wl,--version-script=" + versionScript,
                                "-o",
                                library.toString(),
                                source.toString())
                        .redirectErrorStream(true)
                        .start();
        byte[] output = compile.getInputStream().readAllBytes();
        int status;
        try {
            status = compile.waitFor();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("compiler interrupted", interrupted);
        }
        if (status != 0) {
            throw new IOException(
                    "could not build planted library: "
                            + new String(output, StandardCharsets.UTF_8));
        }
        if (!library.toFile().setReadable(true, false)
                || !library.toFile().setWritable(false, false)) {
            throw new IOException("could not set permissions on " + library);
        }
    }

    private static void share(Path directory) throws IOException {
        Files.createDirectories(directory);
        Path stop = Path.of(SystemUtils.JAVA_IO_TMPDIR).toAbsolutePath().normalize();
        for (Path current = directory.toAbsolutePath().normalize();
                current != null && !current.equals(stop);
                current = current.getParent()) {
            try {
                Set<PosixFilePermission> permissions =
                        java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx");
                Files.setPosixFilePermissions(current, permissions);
            } catch (UnsupportedOperationException notPosix) {
                if (!current.toFile().setReadable(true, false)
                        || !current.toFile().setWritable(true, false)
                        || !current.toFile().setExecutable(true, false)) {
                    throw new IOException("could not share " + current);
                }
            }
        }
    }

    private static void stopQuietly(DB db) {
        if (db == null) {
            return;
        }
        try {
            db.stop();
        } catch (Throwable failure) {
            restoreInterrupt(failure);
        }
    }

    private static void restoreInterrupt(Throwable failure) {
        if (failure instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
    }
}
