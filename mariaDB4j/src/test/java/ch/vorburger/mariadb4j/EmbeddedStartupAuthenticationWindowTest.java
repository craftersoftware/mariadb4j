/*
 * #%L
 * MariaDB4j
 * %%
 * Copyright (C) 2012 - 2023 Michael Vorburger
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

import ch.vorburger.exec.ManagedProcessException;

import org.apache.commons.io.FileUtils;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Security properties for embedded startup when authentication is enabled.
 *
 * <p>A local client can reach the server after it reports ready and before the configured root
 * credential is the only administrative login. Successful startup must leave that client unable to
 * administer the instance, including when the empty-password probe cannot connect.
 */
public class EmbeddedStartupAuthenticationWindowTest {

    private static final String CONFIGURED_ROOT_PASSWORD = "placeholder-configured-root";
    private static final String PLANTED_USER = "planted_admin";
    private static final String PLANTED_PASSWORD = "placeholder-planted";
    private static final String INTERLOPER_ROOT_PASSWORD = "placeholder-interloper";

    @Test
    public void plantedAdministratorCannotAdministerAfterNewEmbeddedDB() throws Exception {
        File tempDir = new File("target/auth-window-planted");
        FileUtils.deleteDirectory(tempDir);
        DBConfiguration configuration = configuration(tempDir);
        AtomicBoolean stop = new AtomicBoolean();
        AtomicBoolean planted = new AtomicBoolean();
        AtomicReference<String> exposure = new AtomicReference<>("not observed");
        Thread client =
                new Thread(
                        () -> {
                            while (!stop.get()) {
                                try {
                                    if (plantAdministrator(
                                            configuration.getPort(), false, exposure)) {
                                        planted.set(true);
                                    } else {
                                        Thread.sleep(25);
                                    }
                                } catch (InterruptedException interrupted) {
                                    return;
                                } catch (SQLException failure) {
                                    if (isStatementFailure(failure)) {
                                        throw new AssertionError(
                                                "local client connected but could not create an"
                                                        + " administrator account",
                                                failure);
                                    }
                                }
                            }
                        },
                        "auth-window-client");
        client.setDaemon(true);
        DB db = null;
        try {
            client.start();
            db = DB.newEmbeddedDB(configuration);
            stop.set(true);
            client.join(5000);
            db.start();
            System.out.println("plantedDuringWindow=" + planted.get() + " " + exposure.get());
            String url = configuration.getURL("mysql");
            Assert.assertFalse(
                    "planted account still administers after newEmbeddedDB (plantedDuringWindow="
                            + planted.get()
                            + ", "
                            + exposure.get()
                            + ")",
                    canAdminister(url, PLANTED_USER, PLANTED_PASSWORD));
            Assert.assertFalse(
                    "empty root password still administers after newEmbeddedDB",
                    canAdminister(url, "root", ""));
            Assert.assertTrue(
                    "configured root password does not administer after newEmbeddedDB returned",
                    canAdminister(url, "root", CONFIGURED_ROOT_PASSWORD));
        } finally {
            stop.set(true);
            stopAndDelete(db, tempDir);
        }
    }

    @Test
    public void probeConnectionFailureDoesNotKeepInterloperRootPassword() throws Exception {
        File tempDir = new File("target/auth-window-probe-failure");
        FileUtils.deleteDirectory(tempDir);
        DBConfiguration configuration = configuration(tempDir);
        AtomicReference<String> exposure = new AtomicReference<>("not observed");
        WindowDB db = new WindowDB(configuration, exposure);
        ManagedProcessException startupFailure = null;
        try {
            try {
                prepareAndSecure(db);
            } catch (ManagedProcessException failure) {
                startupFailure = failure;
            }
            if (startupFailure == null) {
                db.start();
            }
            String url = configuration.getURL("mysql");
            Assert.assertFalse(
                    "interloper-chosen root password still administers (startupFailure="
                            + (startupFailure != null)
                            + ", "
                            + exposure.get()
                            + ")",
                    canAdminister(url, "root", INTERLOPER_ROOT_PASSWORD));
            Assert.assertFalse(
                    "planted account still administers after the empty-password probe failed ("
                            + exposure.get()
                            + ")",
                    canAdminister(url, PLANTED_USER, PLANTED_PASSWORD));
            if (startupFailure == null) {
                Assert.assertTrue(
                        "configured root password does not administer after startup completed",
                        canAdminister(url, "root", CONFIGURED_ROOT_PASSWORD));
                Assert.assertFalse(
                        "empty root password still administers after startup completed",
                        canAdminister(url, "root", ""));
            }
        } finally {
            stopAndDelete(db, tempDir);
        }
    }

    /**
     * Same sequence as {@link DB#newEmbeddedDB(DBConfiguration)} so the attack runs against {@link
     * DB#runMysqlSecureInstallationScript()}.
     */
    private static void prepareAndSecure(DB db) throws ManagedProcessException {
        db.prepareDirectories();
        db.unpackEmbeddedDb();
        db.install();
        if (!db.getConfiguration().isSecurityDisabled()) {
            db.runMysqlSecureInstallationScript();
        }
    }

    private static DBConfiguration configuration(File tempDir) throws ManagedProcessException {
        DBConfigurationBuilder config = DBConfigurationBuilder.newBuilder();
        config.setPort(0);
        config.setSecurityDisabled(false);
        config.setDefaultRootPassword(CONFIGURED_ROOT_PASSWORD);
        config.setDataDir(new File(tempDir, "data"));
        config.setBaseDir(new File(tempDir, "base"));
        config.setTmpDir(new File(tempDir, "tmp").getAbsolutePath());
        config.setDeletingTemporaryBaseAndDataDirsOnShutdown(false);
        return config.build();
    }

    /**
     * Connects with the installer's empty root password and creates another administrator. When
     * {@code replaceRootPassword} is set, also replaces every root account's password so the
     * library's empty-password probe cannot connect.
     *
     * @return true when the empty-password connection succeeded
     */
    private static boolean plantAdministrator(
            int port, boolean replaceRootPassword, AtomicReference<String> exposure)
            throws SQLException {
        try {
            Class.forName("org.mariadb.jdbc.Driver");
        } catch (ClassNotFoundException failure) {
            throw new SQLException("MariaDB JDBC driver is not on the test classpath", failure);
        }
        // TCP to the loopback address, which is the listener opened before secure installation.
        String url = "jdbc:mariadb://127.0.0.1:" + port + "/mysql?sslMode=disable";
        boolean connected = false;
        try (Connection connection = DriverManager.getConnection(url, "root", "")) {
            connected = true;
            try (Statement statement = connection.createStatement()) {
                exposure.set(describeExposure(statement, port));
                statement.execute(
                        "CREATE USER IF NOT EXISTS '"
                                + PLANTED_USER
                                + "'@'%' IDENTIFIED BY '"
                                + PLANTED_PASSWORD
                                + "'");
                statement.execute(
                        "GRANT ALL PRIVILEGES ON *.* TO '"
                                + PLANTED_USER
                                + "'@'%' WITH GRANT OPTION");
                statement.execute(
                        "CREATE USER IF NOT EXISTS '"
                                + PLANTED_USER
                                + "'@'localhost' IDENTIFIED BY '"
                                + PLANTED_PASSWORD
                                + "'");
                statement.execute(
                        "GRANT ALL PRIVILEGES ON *.* TO '"
                                + PLANTED_USER
                                + "'@'localhost' WITH GRANT OPTION");
                if (replaceRootPassword) {
                    List<String> hosts = new ArrayList<>();
                    try (ResultSet roots =
                            statement.executeQuery(
                                    "SELECT Host FROM mysql.user WHERE User='root'")) {
                        while (roots.next()) {
                            hosts.add(roots.getString(1));
                        }
                    }
                    for (String host : hosts) {
                        statement.execute(
                                "ALTER USER 'root'@'"
                                        + host
                                        + "' IDENTIFIED BY '"
                                        + INTERLOPER_ROOT_PASSWORD
                                        + "'");
                    }
                    statement.execute("FLUSH PRIVILEGES");
                }
            }
            return true;
        } catch (SQLException failure) {
            if (connected) {
                throw failure;
            }
            return false;
        }
    }

    private static boolean isStatementFailure(SQLException failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof SQLException sql
                    && sql.getErrorCode() != 1045
                    && !"28000".equals(sql.getSQLState())
                    && !"08S01".equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private static String describeExposure(Statement statement, int port) throws SQLException {
        String bind = "unknown";
        String skipNetworking = "unknown";
        try (ResultSet row =
                statement.executeQuery("SELECT @@bind_address, @@skip_networking, @@port")) {
            if (row.next()) {
                bind = row.getString(1);
                skipNetworking = row.getString(2);
                port = row.getInt(3);
            }
        }
        return "bind_address="
                + bind
                + " skip_networking="
                + skipNetworking
                + " port="
                + port
                + " socket="
                + socketPermissions();
    }

    private static String socketPermissions() {
        File[] sockets = new File(System.getProperty("java.io.tmpdir")).listFiles();
        if (sockets == null) {
            return "unavailable";
        }
        for (File socket : sockets) {
            if (!socket.getName().startsWith("MariaDB4j.") || !socket.getName().endsWith(".sock")) {
                continue;
            }
            try {
                Set<PosixFilePermission> permissions =
                        Files.getPosixFilePermissions(socket.toPath());
                return socket.getName() + " " + permissions;
            } catch (IOException failure) {
                return socket.getName() + " unreadable";
            }
        }
        return "no socket file";
    }

    private static boolean canAdminister(String url, String user, String password) {
        try (Connection connection = DriverManager.getConnection(url, user, password);
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS placeholder_admin_check");
            statement.execute("DROP DATABASE IF EXISTS placeholder_admin_check");
            return true;
        } catch (SQLException failure) {
            return false;
        }
    }

    private static void stopAndDelete(DB db, File tempDir)
            throws IOException, ManagedProcessException {
        if (db != null) {
            db.stop();
        }
        FileUtils.deleteDirectory(tempDir);
        Path socketDir = Path.of(System.getProperty("java.io.tmpdir"));
        File[] sockets = socketDir.toFile().listFiles();
        if (sockets != null) {
            for (File socket : sockets) {
                if (socket.getName().startsWith("MariaDB4j.")
                        && socket.getName().endsWith(".sock")) {
                    Files.deleteIfExists(socket.toPath());
                }
            }
        }
    }

    /**
     * Server startup returns as soon as the database accepts connections. A local client that
     * connects then is the window before {@link DB#runMysqlSecureInstallationScript()} probes for
     * an empty root password.
     */
    private static final class WindowDB extends DB {

        private final AtomicReference<String> exposure;
        private boolean attacked;

        private WindowDB(DBConfiguration config, AtomicReference<String> exposure) {
            super(config);
            this.exposure = exposure;
        }

        @Override
        public synchronized void start() throws ManagedProcessException {
            super.start();
            if (attacked) {
                return;
            }
            attacked = true;
            try {
                plantAdministrator(getConfiguration().getPort(), true, exposure);
            } catch (SQLException failure) {
                throw new AssertionError(
                        "local client connected but could not replace root credentials", failure);
            }
        }
    }
}
