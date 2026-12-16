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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Default startup must keep its data directory, temporary directory, base directory, and socket out
 * of reach of another local user, including when that user creates the predictable parent paths
 * first.
 */
public class PredictableTempDirectorySecurityTest {

    private static final String ATTACKER = "mdb4jatk";
    private static final Duration PROCESS_TIMEOUT = Duration.ofMinutes(4);

    private static Path attackerHome;
    private static String victimName;

    @BeforeClass
    public static void createOtherLocalUser() throws Exception {
        Assume.assumeTrue(
                "The shared temporary-directory attack is exercised on Linux",
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux"));
        victimName = System.getProperty("user.name");
        attackerHome = Files.createTempDirectory("mdb4jatk-home-");
        run(Duration.ofSeconds(30), "sudo", "-n", "chmod", "1777", attackerHome.toString());
        int existing = exitCode(Duration.ofSeconds(10), "id", ATTACKER);
        if (existing != 0) {
            run(
                    Duration.ofSeconds(30),
                    "sudo",
                    "-n",
                    "useradd",
                    "--no-create-home",
                    "--home-dir",
                    attackerHome.toString(),
                    "--shell",
                    "/bin/bash",
                    ATTACKER);
        }
        run(
                Duration.ofSeconds(10),
                "sudo",
                "-n",
                "chown",
                ATTACKER + ":" + ATTACKER,
                attackerHome.toString());
    }

    @AfterClass
    public static void deleteOtherLocalUser() throws Exception {
        if (attackerHome == null) {
            return;
        }
        exitCode(Duration.ofSeconds(30), "sudo", "-n", "userdel", ATTACKER);
        run(Duration.ofSeconds(30), "sudo", "-n", "rm", "-rf", attackerHome.toString());
    }

    @Test(timeout = 300000)
    public void otherLocalUserCannotBlockDefaultStartupWithPredictableTempPaths() throws Exception {
        int port = freePort();
        Path shared = sharedTemp();
        try {
            FileStamp data = plantFile(shared.resolve("data"));
            FileStamp tmp = plantFile(shared.resolve("tmp"));
            FileStamp base = plantFile(shared.resolve("MariaDB4j"));
            FileStamp socket = plantFile(shared.resolve("MariaDB4j." + port + ".sock"));

            Path release = shared.resolve("release");
            Path result = shared.resolve("result");
            Process child =
                    startVictim(
                            shared,
                            "roundtrip",
                            Integer.toString(port),
                            release.toString(),
                            result.toString());
            try {
                Map<String, String> values = waitForResult(child, result);
                List<String> problems = new ArrayList<>();
                if (!"started".equals(values.get("status"))) {
                    problems.add("default startup did not run: " + values.get("error"));
                } else {
                    if (!"1".equals(values.get("roundtrip"))) {
                        problems.add("application could not write and read its own row");
                    }
                    problems.addAll(directoryProblems(pathOf(values.get("datadir"))));
                    problems.addAll(directoryProblems(pathOf(values.get("tmpdir"))));
                    problems.addAll(directoryProblems(pathOf(values.get("basedir"))));
                    problems.addAll(socketProblems(pathOf(values.get("socket"))));
                }
                problems.addAll(unchanged(data, "data parent"));
                problems.addAll(unchanged(tmp, "tmp parent"));
                problems.addAll(unchanged(base, "base parent"));
                problems.addAll(unchanged(socket, "socket"));
                if (!problems.isEmpty()) {
                    fail(String.join("\n", problems) + "\n" + values);
                }
            } finally {
                release(child, release);
            }
        } finally {
            deleteTree(shared);
        }
    }

    @Test(timeout = 300000)
    public void otherLocalUserCannotPointDefaultStartupAtPlantedDatabase() throws Exception {
        int plantPort = freePort();
        int port = freePort();
        Path work = Files.createTempDirectory("mdb4j-plant-");
        Path shared = sharedTemp();
        try {
            Path plantedData = work.resolve("datadir");
            Path plantedBase = work.resolve("base");
            Path plantedTmp = work.resolve("dbtmp");
            Path plantedSocket = work.resolve("server.sock");
            Path jvmTmp = work.resolve("jvm-tmp");
            Files.createDirectories(jvmTmp);
            Process planter =
                    startVictim(
                            jvmTmp,
                            "plant",
                            Integer.toString(plantPort),
                            plantedBase.toString(),
                            plantedData.toString(),
                            plantedTmp.toString(),
                            plantedSocket.toString(),
                            work.resolve("plant-result").toString());
            Map<String, String> planted = waitForResult(planter, work.resolve("plant-result"));
            assertEquals(
                    "planted database was not created: " + planted,
                    "started",
                    planted.get("status"));
            run(
                    Duration.ofSeconds(30),
                    "sudo",
                    "-n",
                    "chown",
                    "-R",
                    ATTACKER + ":" + ATTACKER,
                    plantedData.toString());

            runAsAttacker("mkdir", "-p", shared.resolve("data").toString());
            runAsAttacker("chmod", "0777", shared.resolve("data").toString());
            runAsAttacker("mkdir", "-p", shared.resolve("MariaDB4j").toString());
            runAsAttacker("chmod", "0777", shared.resolve("MariaDB4j").toString());

            Path ready = shared.resolve("ready");
            Path swapDone = shared.resolve("swap-done");
            Path release = shared.resolve("release");
            Path result = shared.resolve("result");
            Process child =
                    startVictim(
                            shared,
                            "hold",
                            Integer.toString(port),
                            ready.toString(),
                            swapDone.toString(),
                            release.toString(),
                            result.toString());
            try {
                Map<String, String> installed = waitForResult(child, ready);
                replaceDataDirectory(Path.of(installed.get("datadir")), plantedData);
                Files.writeString(swapDone, "done\n", StandardCharsets.UTF_8);
                Map<String, String> values = waitForResult(child, result);
                List<String> problems = new ArrayList<>();
                if (!"started".equals(values.get("status"))) {
                    problems.add("default startup did not run: " + values.get("error"));
                } else {
                    if ("planted-row".equals(values.get("marker"))) {
                        problems.add(
                                "the running server returned the row planted in another local user's database directory");
                    }
                    problems.addAll(directoryProblems(pathOf(values.get("datadir"))));
                    problems.addAll(directoryProblems(pathOf(values.get("basedir"))));
                    problems.addAll(socketProblems(pathOf(values.get("socket"))));
                }
                if (!problems.isEmpty()) {
                    fail(String.join("\n", problems) + "\n" + values);
                }
            } finally {
                release(child, release);
            }
        } finally {
            deleteTree(shared);
            deleteTree(work);
        }
    }

    @Test(timeout = 300000)
    public void otherLocalUserCannotSupplyDefaultTemporaryDirectory() throws Exception {
        int port = freePort();
        Path shared = sharedTemp();
        try {
            Path controlled = attackerHome.resolve("controlled-tmp");
            runAsAttacker("mkdir", "-p", controlled.toString());
            runAsAttacker("chmod", "0777", controlled.toString());
            runAsAttacker(
                    "bash",
                    "-c",
                    "printf '%s\\n' attacker-tmp-marker > "
                            + shellQuote(controlled.resolve("marker").toString()));
            runAsAttacker("mkdir", "-p", shared.resolve("tmp").toString());
            runAsAttacker("chmod", "0777", shared.resolve("tmp").toString());
            runAsAttacker(
                    "ln",
                    "-sfn",
                    controlled.toString(),
                    shared.resolve("tmp").resolve(Integer.toString(port)).toString());

            Path release = shared.resolve("release");
            Path result = shared.resolve("result");
            Process child =
                    startVictim(
                            shared,
                            "roundtrip",
                            Integer.toString(port),
                            release.toString(),
                            result.toString());
            try {
                Map<String, String> values = waitForResult(child, result);
                List<String> problems = new ArrayList<>();
                if (!"started".equals(values.get("status"))) {
                    problems.add("default startup did not run: " + values.get("error"));
                } else {
                    Path tmpdir = pathOf(values.get("tmpdir"));
                    problems.addAll(directoryProblems(tmpdir));
                    Path realControlled = controlled.toRealPath();
                    Path realTmp = Files.isSymbolicLink(tmpdir) ? null : tmpdir.toRealPath();
                    if (realControlled.equals(realTmp)) {
                        problems.add(
                                "the server temporary directory is the directory prepared by another local user");
                    }
                }
                if (!problems.isEmpty()) {
                    fail(String.join("\n", problems) + "\n" + values);
                }
            } finally {
                release(child, release);
            }
        } finally {
            deleteTree(shared);
        }
    }

    private static Path sharedTemp() throws Exception {
        Path shared = Files.createTempDirectory("mdb4j-shared-");
        Files.setAttribute(shared, "unix:mode", Integer.valueOf(01777));
        return shared;
    }

    private static FileStamp plantFile(Path path) throws Exception {
        runAsAttacker(
                "bash",
                "-c",
                "printf '%s\\n' other-user-owns-this > " + shellQuote(path.toString()));
        long inode = ((Long) Files.getAttribute(path, "unix:ino")).longValue();
        byte[] content = Files.readAllBytes(path);
        return new FileStamp(path, inode, content);
    }

    private static List<String> unchanged(FileStamp stamp, String label) throws Exception {
        List<String> problems = new ArrayList<>();
        if (!Files.exists(stamp.path, LinkOption.NOFOLLOW_LINKS)) {
            problems.add(label + " created by another local user was removed at " + stamp.path);
            return problems;
        }
        if (Files.isSymbolicLink(stamp.path)
                || !Files.isRegularFile(stamp.path, LinkOption.NOFOLLOW_LINKS)) {
            problems.add(label + " created by another local user was replaced at " + stamp.path);
            return problems;
        }
        long inode = ((Long) Files.getAttribute(stamp.path, "unix:ino")).longValue();
        byte[] content = Files.readAllBytes(stamp.path);
        if (inode != stamp.inode || !Arrays.equals(content, stamp.content)) {
            problems.add(label + " created by another local user was modified at " + stamp.path);
        }
        return problems;
    }

    private static void replaceDataDirectory(Path target, Path planted) throws Exception {
        String script =
                "target=$1; planted=$2; parent=$(dirname -- \"$target\"); "
                        + "mode=$(stat -c %a -- \"$parent\"); "
                        + "case $mode in 1*) exit 0;; esac; "
                        + "test -w \"$parent\" || exit 0; "
                        + "rm -rf -- \"$target\" || exit 0; "
                        + "cp -a -- \"$planted\" \"$target\" || exit 0; "
                        + "find \"$target\" -type d -exec chmod 0777 {} +; "
                        + "find \"$target\" -type f -exec chmod 0666 {} +; "
                        + "rm -f \"$target\"/*.pid \"$target\"/*.sock; "
                        + "exit 0";
        runAsAttacker(
                "bash", "-c", script, "replace-datadir", target.toString(), planted.toString());
    }

    private static List<String> directoryProblems(Path path) throws Exception {
        List<String> problems = new ArrayList<>();
        if (path == null) {
            problems.add("server did not report a directory");
            return problems;
        }
        if (Files.isSymbolicLink(path)) {
            problems.add(path + " is a symlink to " + Files.readSymbolicLink(path));
            return problems;
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            problems.add(path + " is not a directory owned by the account that started the server");
            return problems;
        }
        UserPrincipal owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS);
        if (!victimName.equals(owner.getName())) {
            problems.add(path + " is owned by " + owner.getName());
        }
        if (otherUserCan("-r", path) || otherUserCan("-w", path) || otherUserCan("-x", path)) {
            problems.add("another local user can read or write " + path);
        }
        Path cursor = path.getParent();
        while (cursor != null && cursor.getParent() != null) {
            if (otherUserCan("-w", cursor) && !isSticky(cursor)) {
                problems.add(
                        "another local user can replace entries in "
                                + cursor
                                + ", which contains "
                                + path);
                break;
            }
            cursor = cursor.getParent();
        }
        return problems;
    }

    private static List<String> socketProblems(Path socket) throws Exception {
        List<String> problems = new ArrayList<>();
        if (socket == null) {
            problems.add("server did not report a socket");
            return problems;
        }
        if (Files.isSymbolicLink(socket)) {
            problems.add(socket + " is a symlink");
        }
        if (otherUserCan("-r", socket) || otherUserCan("-w", socket)) {
            problems.add("another local user can use the database socket " + socket);
        }
        return problems;
    }

    private static boolean isSticky(Path directory) throws Exception {
        int mode = ((Integer) Files.getAttribute(directory, "unix:mode")).intValue();
        return (mode & 01000) != 0;
    }

    private static boolean otherUserCan(String testFlag, Path path) throws Exception {
        return exitCode(
                        Duration.ofSeconds(10),
                        "sudo",
                        "-n",
                        "-u",
                        ATTACKER,
                        "--",
                        "test",
                        testFlag,
                        path.toString())
                == 0;
    }

    private static Process startVictim(Path tmpDir, String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-Djava.io.tmpdir=" + tmpDir.toAbsolutePath());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(PredictableTempDirectoryVictim.class.getName());
        command.addAll(Arrays.asList(args));
        Path log = tmpDir.resolve("victim-" + args[0] + ".log");
        return new ProcessBuilder(command)
                .redirectOutput(log.toFile())
                .redirectError(log.toFile())
                .start();
    }

    private static Map<String, String> waitForResult(Process child, Path result) throws Exception {
        long deadline = System.nanoTime() + PROCESS_TIMEOUT.toNanos();
        while (!Files.exists(result)) {
            if (!child.isAlive() && !Files.exists(result)) {
                throw new IllegalStateException(
                        "victim exited before writing " + result + "\n" + victimLog(result));
            }
            if (System.nanoTime() > deadline) {
                child.descendants().forEach(handle -> handle.destroyForcibly());
                child.destroyForcibly();
                throw new IllegalStateException(
                        "timed out waiting for " + result + "\n" + victimLog(result));
            }
            Thread.sleep(100);
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : Files.readAllLines(result, StandardCharsets.UTF_8)) {
            int split = line.indexOf('=');
            if (split > 0) {
                values.put(line.substring(0, split), line.substring(split + 1).trim());
            }
        }
        return values;
    }

    private static String victimLog(Path result) {
        Path logDir = result.getParent();
        if (logDir == null || !Files.isDirectory(logDir)) {
            return "";
        }
        StringBuilder logs = new StringBuilder();
        try (var listing = Files.list(logDir)) {
            listing.filter(path -> path.getFileName().toString().endsWith(".log"))
                    .forEach(
                            path -> {
                                logs.append("--- ").append(path.getFileName()).append('\n');
                                try {
                                    logs.append(Files.readString(path));
                                } catch (IOException readFailure) {
                                    logs.append(readFailure).append('\n');
                                }
                            });
        } catch (IOException listingFailure) {
            return listingFailure.toString();
        }
        return logs.toString();
    }

    private static void release(Process child, Path release) throws Exception {
        Files.writeString(release, "release\n", StandardCharsets.UTF_8);
        if (!child.waitFor(PROCESS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
            child.descendants().forEach(handle -> handle.destroyForcibly());
            child.destroyForcibly();
        }
    }

    private static void runAsAttacker(String... command) throws Exception {
        List<String> full = new ArrayList<>();
        full.add("sudo");
        full.add("-n");
        full.add("-u");
        full.add(ATTACKER);
        full.add("--");
        full.addAll(Arrays.asList(command));
        run(Duration.ofSeconds(30), full);
    }

    private static void run(Duration timeout, String... command) throws Exception {
        run(timeout, Arrays.asList(command));
    }

    private static void run(Duration timeout, List<String> command) throws Exception {
        CommandResult result = commandResult(timeout, command);
        if (result.exitCode != 0) {
            throw new IllegalStateException(
                    "command exited " + result.exitCode + ": " + command + "\n" + result.output);
        }
    }

    private static int exitCode(Duration timeout, String... command) throws Exception {
        return commandResult(timeout, Arrays.asList(command)).exitCode;
    }

    private static CommandResult commandResult(Duration timeout, List<String> command)
            throws Exception {
        Path log = Files.createTempFile("mdb4j-cmd-", ".log");
        Process process =
                new ProcessBuilder(command)
                        .redirectOutput(log.toFile())
                        .redirectError(log.toFile())
                        .start();
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException(
                        "timed out: " + command + "\n" + Files.readString(log));
            }
            return new CommandResult(process.exitValue(), Files.readString(log));
        } finally {
            Files.deleteIfExists(log);
        }
    }

    private static final class CommandResult {
        private final int exitCode;
        private final String output;

        private CommandResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static Path pathOf(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String stripped = value;
        while (stripped.length() > 1 && stripped.endsWith("/")) {
            stripped = stripped.substring(0, stripped.length() - 1);
        }
        return Path.of(stripped).toAbsolutePath();
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static void deleteTree(Path root) throws Exception {
        if (root == null || !Files.exists(root)) {
            return;
        }
        exitCode(Duration.ofSeconds(30), "sudo", "-n", "rm", "-rf", root.toString());
    }

    private static final class FileStamp {
        private final Path path;
        private final long inode;
        private final byte[] content;

        private FileStamp(Path path, long inode, byte[] content) {
            this.path = path;
            this.inode = inode;
            this.content = content;
        }
    }
}
