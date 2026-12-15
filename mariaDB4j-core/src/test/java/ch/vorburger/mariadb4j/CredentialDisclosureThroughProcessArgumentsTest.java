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
package ch.vorburger.mariadb4j;

import static org.junit.jupiter.api.Assertions.fail;

import ch.vorburger.exec.ManagedProcess;
import ch.vorburger.exec.ManagedProcessException;
import ch.vorburger.mariadb4j.DBConfiguration.Executable;

import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.EnumSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Administration commands must keep the caller-supplied database password out of the client process
 * argument vector and out of log output. On Linux that argument vector is world-readable for the
 * life of the process.
 */
@EnabledOnOs(OS.LINUX)
public class CredentialDisclosureThroughProcessArgumentsTest {

    private static final String ACCOUNT = "appuser";
    private static final String SCHEMA = "appdb";
    private static final String OTHER_USER_ENV = "MARIADB4J_OTHER_USER";

    private Path work;
    private Path pidFile;
    private Path client;
    private String databasePassword;
    private PrintStream originalErr;
    private ByteArrayOutputStream logs;

    @BeforeEach
    void setUp() throws IOException {
        work = Files.createTempDirectory("mariadb4j-argv-");
        pidFile = work.resolve("client.pid");
        client = work.resolve("admin-client");
        databasePassword = newPassword();
        Files.writeString(
                client,
                "#!/bin/sh\n"
                        + "echo $$ > '"
                        + pidFile.toAbsolutePath()
                        + "'\n"
                        + "sleep 3\n"
                        + "exit 0\n",
                StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(
                client,
                EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE));
        logs = new ByteArrayOutputStream();
        originalErr = System.err;
        System.setErr(new PrintStream(logs, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void tearDown() throws IOException {
        if (originalErr != null) {
            System.setErr(originalErr);
        }
        if (work != null) {
            FileUtils.deleteDirectory(work.toFile());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "RUN",
                "RUN_IN_SCHEMA",
                "RUN_FORCED",
                "SOURCE_CLASSPATH",
                "SOURCE_CLASSPATH_FORCED",
                "SOURCE_STREAM",
                "CREATE_DB",
                "DUMP_SQL",
                "DUMP_XML"
            })
    void databasePasswordIsNotVisibleToOtherLocalUsers(String administration) throws Exception {
        DB db = databaseWithClient(client);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<ObservedProcess> pending = executor.submit(this::observeClient);
        Exception failure = null;
        try {
            Administration.valueOf(administration).invoke(db, ACCOUNT, databasePassword, work);
        } catch (Exception e) {
            failure = e;
        } finally {
            executor.shutdown();
        }
        ObservedProcess observed = pending.get(10, TimeUnit.SECONDS);
        assertPasswordHidden(observed, logs.toByteArray(), databasePassword);
        rethrowWithoutPassword(failure, databasePassword);
    }

    private static DB databaseWithClient(Path client) throws ManagedProcessException {
        Path base = client.getParent().resolve("base");
        Path data = client.getParent().resolve("data");
        Path tmp = client.getParent().resolve("tmp");
        Path lib = client.getParent().resolve("lib");
        DBConfigurationBuilder builder = DBConfigurationBuilder.newBuilder();
        builder.setBaseDir(base.toFile());
        builder.setDataDir(data.toFile());
        builder.setLibDir(lib.toFile());
        builder.setTmpDir(tmp.toString());
        builder.setSocket(client.getParent().resolve("db.sock").toString());
        builder.setPort(0);
        builder.setDeletingTemporaryBaseAndDataDirsOnShutdown(false);
        builder.setUnpackingFromClasspath(false);
        String executable = client.toAbsolutePath().toString();
        builder.setExecutable(Executable.Client, executable);
        builder.setExecutable(Executable.Dump, executable);
        DB db = new DB(builder.build());
        db.prepareDirectories();
        return db;
    }

    private ObservedProcess observeClient() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(pidFile) && Files.size(pidFile) > 0) {
                String pid = Files.readString(pidFile).trim();
                if (pid.matches("[0-9]+")) {
                    Path cmdline = Path.of("/proc", pid, "cmdline");
                    // procfs reports a zero size for cmdline even when the bytes are present.
                    byte[] commandLine = readIfPresent(cmdline);
                    if (commandLine != null && commandLine.length > 0) {
                        boolean worldReadable =
                                Files.getPosixFilePermissions(cmdline)
                                        .contains(PosixFilePermission.OTHERS_READ);
                        byte[] otherUserView = readAsOtherLocalUser(cmdline);
                        return new ObservedProcess(commandLine, worldReadable, otherUserView);
                    }
                }
            }
            Thread.sleep(5);
        }
        return new ObservedProcess(null, false, null);
    }

    private static byte[] readIfPresent(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] readAsOtherLocalUser(Path cmdline) throws Exception {
        String otherUser = System.getenv(OTHER_USER_ENV);
        if (otherUser == null || otherUser.isBlank()) {
            return null;
        }
        Process process =
                new ProcessBuilder("sudo", "-n", "-u", otherUser, "cat", "--", cmdline.toString())
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        byte[] output = process.getInputStream().readAllBytes();
        if (!process.waitFor(3, TimeUnit.SECONDS) || process.exitValue() != 0) {
            return null;
        }
        return output;
    }

    private static void assertPasswordHidden(
            ObservedProcess observed, byte[] logBytes, String password) {
        if (observed.commandLine == null) {
            fail("administration command did not expose a process argument vector to check");
        }
        if (!observed.worldReadable) {
            fail("administration process argument vector is not readable by other local users");
        }
        boolean inArguments = contains(observed.commandLine, password);
        boolean inOtherUserView =
                observed.otherUserView != null && contains(observed.otherUserView, password);
        boolean inLogs = contains(logBytes, password);
        if (inArguments || inOtherUserView || inLogs) {
            StringBuilder message = new StringBuilder("database password was disclosed");
            if (inArguments) {
                message.append(" through the process argument vector");
            }
            if (inOtherUserView) {
                message.append(" to another local user");
            }
            if (inLogs) {
                message.append(" through log output");
            }
            fail(message.toString());
        }
        if (System.getenv(OTHER_USER_ENV) != null && observed.otherUserView == null) {
            fail("another local user could not read the administration process argument vector");
        }
    }

    private static void rethrowWithoutPassword(Exception failure, String password)
            throws Exception {
        if (failure == null) {
            return;
        }
        String text = String.valueOf(failure.getMessage());
        if (text.contains(password)) {
            throw new AssertionError(
                    "administration command failed and the failure text included the database password");
        }
        throw failure;
    }

    private static boolean contains(byte[] haystack, String needle) {
        if (haystack == null || needle == null) {
            return false;
        }
        byte[] needleBytes = needle.getBytes(StandardCharsets.UTF_8);
        if (needleBytes.length == 0 || haystack.length < needleBytes.length) {
            return false;
        }
        for (int i = 0; i <= haystack.length - needleBytes.length; i++) {
            boolean matched = true;
            for (int j = 0; j < needleBytes.length; j++) {
                if (haystack[i + j] != needleBytes[j]) {
                    matched = false;
                    break;
                }
            }
            if (matched) {
                return true;
            }
        }
        return false;
    }

    private static String newPassword() {
        byte[] raw = new byte[18];
        new SecureRandom().nextBytes(raw);
        StringBuilder hex = new StringBuilder(raw.length * 2);
        for (byte value : raw) {
            hex.append(Character.forDigit((value >> 4) & 0xf, 16));
            hex.append(Character.forDigit(value & 0xf, 16));
        }
        return hex.toString();
    }

    private static final class ObservedProcess {
        private final byte[] commandLine;
        private final boolean worldReadable;
        private final byte[] otherUserView;

        private ObservedProcess(byte[] commandLine, boolean worldReadable, byte[] otherUserView) {
            this.commandLine = commandLine;
            this.worldReadable = worldReadable;
            this.otherUserView = otherUserView;
        }
    }

    private enum Administration {
        RUN {
            @Override
            void invoke(DB db, String user, String password, Path work) throws Exception {
                db.run("SELECT 1", user, password);
            }
        },
        RUN_IN_SCHEMA {
            @Override
            void invoke(DB db, String user, String password, Path work) throws Exception {
                db.run("SELECT 1", user, password, SCHEMA);
            }
        },
        RUN_FORCED {
            @Override
            void invoke(DB db, String user, String password, Path work) throws Exception {
                db.run("SELECT 1", user, password, SCHEMA, true);
            }
        },
        SOURCE_CLASSPATH {
            @Override
            void invoke(DB db, String user, String password, Path work) throws Exception {
                db.source("admin-noop.sql", user, password, SCHEMA);
            }
        },
        SOURCE_CLASSPATH_FORCED {
            @Override
            void invoke(DB db, String user, String password, Path work) throws Exception {
                db.source("admin-noop.sql", user, password, SCHEMA, true);
            }
        },
        SOURCE_STREAM {
            @Override
            void invoke(DB db, String user, String password, Path work) throws Exception {
                db.source(
                        new ByteArrayInputStream("SELECT 1;\n".getBytes(StandardCharsets.UTF_8)),
                        user,
                        password,
                        SCHEMA);
            }
        },
        CREATE_DB {
            @Override
            void invoke(DB db, String user, String password, Path work) throws Exception {
                db.createDB(SCHEMA, user, password);
            }
        },
        DUMP_SQL {
            @Override
            void invoke(DB db, String user, String password, Path work) throws Exception {
                ManagedProcess process =
                        db.dumpSQL(work.resolve("dump.sql").toFile(), SCHEMA, user, password);
                process.start();
                process.waitForExit();
            }
        },
        DUMP_XML {
            @Override
            void invoke(DB db, String user, String password, Path work) throws Exception {
                ManagedProcess process =
                        db.dumpXML(work.resolve("dump.xml").toFile(), SCHEMA, user, password);
                process.start();
                process.waitForExit();
            }
        };

        abstract void invoke(DB db, String user, String password, Path work) throws Exception;
    }
}
