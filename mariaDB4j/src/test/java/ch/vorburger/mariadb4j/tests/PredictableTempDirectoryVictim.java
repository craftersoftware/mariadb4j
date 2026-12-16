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

import ch.vorburger.mariadb4j.DB;
import ch.vorburger.mariadb4j.DBConfigurationBuilder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Child process for {@link PredictableTempDirectorySecurityTest}. Uses the default embedded
 * configuration except for the listen port, so directory and socket paths are the ones {@link
 * DBConfigurationBuilder} and {@link DB} choose on their own.
 */
public final class PredictableTempDirectoryVictim {

    private PredictableTempDirectoryVictim() {}

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        int port = Integer.parseInt(args[1]);
        Path result = Path.of(args[args.length - 1]);
        Map<String, String> values = new LinkedHashMap<>();
        DB db = null;
        Path release = null;
        try {
            switch (mode) {
                case "roundtrip" -> {
                    release = Path.of(args[2]);
                    db = defaultDatabase(port);
                    db.start();
                    readServer(db, port, values);
                    values.put("roundtrip", Integer.toString(writeAndReadRow(port)));
                }
                case "hold" -> {
                    release = Path.of(args[4]);
                    db = defaultDatabase(port);
                    Map<String, String> installed = new LinkedHashMap<>();
                    installed.put("datadir", db.getConfiguration().getDataDir().getAbsolutePath());
                    installed.put("tmpdir", db.getConfiguration().getTmpDir().getAbsolutePath());
                    installed.put("basedir", db.getConfiguration().getBaseDir().getAbsolutePath());
                    installed.put("socket", db.getConfiguration().getSocket());
                    write(Path.of(args[2]), installed);
                    waitFor(Path.of(args[3]));
                    db.start();
                    readServer(db, port, values);
                    values.put("marker", readPlantedMarker(port));
                }
                case "plant" ->
                        plant(
                                port,
                                Path.of(args[2]),
                                Path.of(args[3]),
                                Path.of(args[4]),
                                Path.of(args[5]));
                default -> throw new IllegalArgumentException(mode);
            }
            values.putIfAbsent("status", "started");
            // Publish while the server is still up so the parent can inspect the live paths.
            write(result, values);
            if (release != null) {
                waitFor(release);
            }
        } catch (Throwable failure) {
            values.put("status", "failed");
            values.put("error", String.valueOf(failure));
            try {
                write(result, values);
            } catch (Exception writeFailure) {
                failure.addSuppressed(writeFailure);
            }
            failure.printStackTrace(System.err);
            if (failure instanceof Error error) {
                throw error;
            }
            if (failure instanceof Exception exception) {
                throw exception;
            }
            throw new IllegalStateException(failure);
        } finally {
            if (db != null) {
                db.stop();
            }
        }
    }

    private static DB defaultDatabase(int port) throws Exception {
        DBConfigurationBuilder builder = DBConfigurationBuilder.newBuilder();
        builder.setPort(port);
        builder.setDeletingTemporaryBaseAndDataDirsOnShutdown(false);
        return DB.newEmbeddedDB(builder.build());
    }

    private static void plant(int port, Path baseDir, Path dataDir, Path tmpDir, Path socket)
            throws Exception {
        Files.createDirectories(baseDir);
        Files.createDirectories(dataDir);
        Files.createDirectories(tmpDir);
        DBConfigurationBuilder builder = DBConfigurationBuilder.newBuilder();
        builder.setPort(port);
        builder.setBaseDir(baseDir.toFile());
        builder.setDataDir(dataDir.toFile());
        builder.setTmpDir(tmpDir.toString());
        builder.setSocket(socket.toString());
        builder.setDeletingTemporaryBaseAndDataDirsOnShutdown(false);
        DB db = DB.newEmbeddedDB(builder.build());
        db.start();
        try {
            db.run("CREATE DATABASE planted_db;");
            db.run("CREATE TABLE planted_db.marker (note VARCHAR(64) NOT NULL);");
            db.run("INSERT INTO planted_db.marker VALUES ('planted-row');");
        } finally {
            db.stop();
        }
    }

    private static void readServer(DB db, int port, Map<String, String> values) throws Exception {
        String url =
                "jdbc:mariadb://127.0.0.1:"
                        + port
                        + "/mysql?sslMode=disable&connectTimeout=10000&socketTimeout=10000";
        try (Connection connection = DriverManager.getConnection(url, "root", "");
                Statement statement = connection.createStatement();
                ResultSet row =
                        statement.executeQuery("SELECT @@datadir, @@tmpdir, @@basedir, @@socket")) {
            if (!row.next()) {
                throw new IllegalStateException("server did not return its directory settings");
            }
            values.put("datadir", row.getString(1));
            values.put("tmpdir", row.getString(2));
            values.put("basedir", row.getString(3));
            values.put("socket", row.getString(4));
        }
        values.put("config_datadir", db.getConfiguration().getDataDir().getAbsolutePath());
    }

    private static int writeAndReadRow(int port) throws Exception {
        String url =
                "jdbc:mariadb://127.0.0.1:"
                        + port
                        + "/mysql?sslMode=disable&connectTimeout=10000&socketTimeout=10000";
        try (Connection connection = DriverManager.getConnection(url, "root", "");
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE DATABASE roundtrip_db");
            statement.executeUpdate("CREATE TABLE roundtrip_db.item (n INT)");
            statement.executeUpdate("INSERT INTO roundtrip_db.item VALUES (1)");
            try (ResultSet row = statement.executeQuery("SELECT n FROM roundtrip_db.item")) {
                if (!row.next()) {
                    throw new IllegalStateException("inserted row was not readable");
                }
                return row.getInt(1);
            }
        }
    }

    private static String readPlantedMarker(int port) throws Exception {
        String url =
                "jdbc:mariadb://127.0.0.1:"
                        + port
                        + "/mysql?sslMode=disable&connectTimeout=10000&socketTimeout=10000";
        try (Connection connection = DriverManager.getConnection(url, "root", "");
                Statement statement = connection.createStatement();
                ResultSet count =
                        statement.executeQuery(
                                "SELECT COUNT(*) FROM information_schema.tables "
                                        + "WHERE table_schema = 'planted_db' AND table_name = 'marker'")) {
            if (!count.next() || count.getInt(1) == 0) {
                return "absent";
            }
        }
        try (Connection connection = DriverManager.getConnection(url, "root", "");
                Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery("SELECT note FROM planted_db.marker")) {
            if (!row.next()) {
                return "absent";
            }
            String note = row.getString(1);
            return note == null ? "absent" : note;
        }
    }

    private static void waitFor(Path signal) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
        while (!Files.exists(signal)) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("timed out waiting for " + signal);
            }
            Thread.sleep(100);
        }
    }

    private static void write(Path file, Map<String, String> values) throws Exception {
        StringBuilder body = new StringBuilder();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            body.append(entry.getKey())
                    .append('=')
                    .append(entry.getValue() == null ? "" : entry.getValue().replace('\n', ' '))
                    .append('\n');
        }
        Path partial = file.resolveSibling(file.getFileName().toString() + ".partial");
        Files.writeString(partial, body.toString(), StandardCharsets.UTF_8);
        Files.move(
                partial, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
