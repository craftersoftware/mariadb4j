/*
 * #%L
 * MariaDB4j
 * %%
 * Copyright (C) 2012 - 2026 Michael Vorburger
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

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.truth.Truth.assertWithMessage;

import ch.vorburger.mariadb4j.DB;
import ch.vorburger.mariadb4j.DBConfigurationBuilder;

import org.apache.commons.lang3.SystemUtils;
import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

/**
 * A local account that is not the database user must not be able to keep an embedded server with a
 * fixed port from accepting queries by occupying the default port-derived socket path in the shared
 * temporary directory. The occupied node must still belong to that other account after startup.
 */
public class PredictableSocketPathDenialOfServiceTest {

    private static final String OTHER_LOCAL_USER = "nobody";
    private static final int STICKY_BIT = 1 << 9;

    private enum OccupiedNode {
        FILE,
        DIRECTORY,
        SOCKET
    }

    @Test
    public void otherUsersFileDoesNotDenyRepeatedStartup() throws Exception {
        assertStartupSurvivesOccupation(OccupiedNode.FILE, 2);
    }

    @Test
    public void otherUsersDirectoryDoesNotDenyStartup() throws Exception {
        assertStartupSurvivesOccupation(OccupiedNode.DIRECTORY, 1);
    }

    @Test
    public void otherUsersSocketDoesNotDenyStartup() throws Exception {
        assertStartupSurvivesOccupation(OccupiedNode.SOCKET, 1);
    }

    private static void assertStartupSurvivesOccupation(OccupiedNode node, int startups)
            throws Exception {
        Assume.assumeTrue(SystemUtils.IS_OS_LINUX || SystemUtils.IS_OS_MAC_OSX);
        assertSharedTempDirectoryAllowsOtherUsers();

        int port = freePort();
        Path occupied = predictableSocket(port);
        removeOccupied(occupied);
        occupyAsOtherUser(occupied, node);
        try {
            Object owner = Files.getAttribute(occupied, "unix:uid");
            Object inode = Files.getAttribute(occupied, "unix:ino");
            assertWithMessage("occupation must be created by a different local account")
                    .that(owner)
                    .isNotEqualTo(currentUid());

            DBConfigurationBuilder config = DBConfigurationBuilder.newBuilder();
            config.setPort(port);
            DB db = DB.newEmbeddedDB(config.build());
            try {
                for (int remaining = startups; remaining > 0; remaining--) {
                    db.start();
                    assertQuery(config);
                    db.stop();
                }
                assertWithMessage("startup must not take over another user's socket path")
                        .that(Files.getAttribute(occupied, "unix:uid"))
                        .isEqualTo(owner);
                assertThat(Files.getAttribute(occupied, "unix:ino")).isEqualTo(inode);
            } finally {
                db.stop();
            }
        } finally {
            removeOccupied(occupied);
        }
    }

    /** Path a local user can derive from the fixed port alone, matching the default socket name. */
    private static Path predictableSocket(int port) throws IOException {
        return new File(SystemUtils.JAVA_IO_TMPDIR + "/MariaDB4j." + port + ".sock")
                .getCanonicalFile()
                .toPath();
    }

    private static void assertQuery(DBConfigurationBuilder config) throws Exception {
        try (Connection connection =
                        DriverManager.getConnection(config.getURL("mysql"), "root", "root");
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT 1")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isEqualTo(1);
        }
    }

    private static void assertSharedTempDirectoryAllowsOtherUsers() throws IOException {
        Path tempDirectory = Path.of(SystemUtils.JAVA_IO_TMPDIR).toRealPath();
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(tempDirectory);
        assertWithMessage("default temporary directory is shared by local users")
                .that(permissions)
                .containsAtLeast(
                        PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE);
        int mode = (int) Files.getAttribute(tempDirectory, "unix:mode");
        assertWithMessage("default temporary directory is sticky")
                .that(mode & STICKY_BIT)
                .isNotEqualTo(0);
    }

    private static void occupyAsOtherUser(Path occupied, OccupiedNode node)
            throws IOException, InterruptedException {
        switch (node) {
            case FILE ->
                    run(
                            List.of(
                                    "sudo",
                                    "-n",
                                    "-u",
                                    OTHER_LOCAL_USER,
                                    "touch",
                                    occupied.toString()));
            case DIRECTORY ->
                    run(
                            List.of(
                                    "sudo",
                                    "-n",
                                    "-u",
                                    OTHER_LOCAL_USER,
                                    "mkdir",
                                    occupied.toString()));
            case SOCKET ->
                    run(
                            List.of(
                                    "sudo",
                                    "-n",
                                    "-u",
                                    OTHER_LOCAL_USER,
                                    "python3",
                                    "-c",
                                    "import socket,sys; s=socket.socket(socket.AF_UNIX); s.bind(sys.argv[1])",
                                    occupied.toString()));
        }
    }

    private static void removeOccupied(Path occupied) throws IOException, InterruptedException {
        String name = occupied.getFileName().toString();
        if (!name.startsWith("MariaDB4j.") || !name.endsWith(".sock")) {
            throw new IllegalArgumentException("Refusing to remove " + occupied);
        }
        run(List.of("sudo", "-n", "rm", "-rf", occupied.toString()));
    }

    private static void run(List<String> command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        int status = process.waitFor();
        if (status != 0) {
            throw new IllegalStateException(
                    "Command failed with status "
                            + status
                            + ": "
                            + String.join(" ", command)
                            + "\n"
                            + new String(output, StandardCharsets.UTF_8));
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static int currentUid() throws IOException {
        Path probe = Files.createTempFile("mariadb4j-uid-", ".tmp");
        try {
            return (int) Files.getAttribute(probe, "unix:uid");
        } finally {
            Files.deleteIfExists(probe);
        }
    }
}
