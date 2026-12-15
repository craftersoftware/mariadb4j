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

import static com.google.common.truth.Truth.assertWithMessage;

import ch.vorburger.mariadb4j.DB;
import ch.vorburger.mariadb4j.MariaDB4jService;
import ch.vorburger.mariadb4j.springframework.MariaDB4jCoreSpringService;

import com.google.common.base.Splitter;

import org.junit.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.NoRouteToHostException;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Default embedded starts must not let a client that reaches a non-loopback address read or change
 * databases without credentials.
 */
public class DefaultConfigurationRemoteAccessTest {

    private static final Splitter WHITESPACE =
            Splitter.on(Pattern.compile("\\s+")).omitEmptyStrings();
    private static final Splitter COLON = Splitter.on(':');

    @Test
    public void newEmbeddedDbOnAPortRejectsUnauthenticatedNetworkClient() throws Exception {
        int port = freePort();
        DB db = DB.newEmbeddedDB(port);
        db.start();
        try {
            assertNoUnauthenticatedNetworkAccess(port);
        } finally {
            db.stop();
        }
    }

    @Test
    public void serviceStartRejectsUnauthenticatedNetworkClient() throws Exception {
        int port = freePort();
        MariaDB4jService service = new MariaDB4jService();
        service.getConfiguration().setPort(port);
        service.start();
        try {
            assertNoUnauthenticatedNetworkAccess(port);
        } finally {
            service.stop();
        }
    }

    @Test
    public void coreSpringServiceStartRejectsUnauthenticatedNetworkClient() throws Exception {
        int port = freePort();
        MariaDB4jCoreSpringService service = new MariaDB4jCoreSpringService();
        service.setDefaultPort(port);
        service.start();
        try {
            assertNoUnauthenticatedNetworkAccess(port);
        } finally {
            service.stop();
        }
    }

    /**
     * A client that opens TCP to a non-loopback address of this host, with an arbitrary account and
     * no password, must not be able to read privilege data or create a database.
     */
    static void assertNoUnauthenticatedNetworkAccess(int port) throws Exception {
        List<InetAddress> targets = nonLoopbackAddresses();
        assertWithMessage("this host has no non-loopback address to probe")
                .that(targets)
                .isNotEmpty();

        boolean connected = false;
        for (InetAddress target : targets) {
            ProbeResult result = probe(target, port);
            assertWithMessage(
                            "unauthenticated client at %s read or changed the embedded database",
                            target.getHostAddress())
                    .that(result.exploited)
                    .isFalse();
            connected = connected || result.connected;
        }
        assertWithMessage(
                        "the database is listening beyond loopback on port %s, but no probe completed"
                                + " an authorization decision",
                        port)
                .that(listensBeyondLoopback(port) && !connected)
                .isFalse();
    }

    private static ProbeResult probe(InetAddress target, int port) throws Exception {
        String url =
                "jdbc:mariadb://"
                        + jdbcHost(target)
                        + ":"
                        + port
                        + "/mysql?sslMode=disable&connectTimeout=5000&socketTimeout=5000";
        DriverManager.setLoginTimeout(5);
        // The probe account presents no password. Any name is enough when grant checks are skipped.
        String account = "remote_probe";
        boolean readPrivilegeTable = false;
        try (Connection connection = DriverManager.getConnection(url, account, "")) {
            try (Statement statement = connection.createStatement()) {
                try (ResultSet rows = statement.executeQuery("SELECT user FROM mysql.user")) {
                    rows.next();
                }
                readPrivilegeTable = true;
                statement.execute("CREATE DATABASE remote_probe_db");
            }
            return ProbeResult.exploited();
        } catch (SQLException e) {
            if (readPrivilegeTable) {
                return ProbeResult.exploited();
            }
            if (isUnreachable(e)) {
                return ProbeResult.unreachable();
            }
            if (isDenied(e)) {
                return ProbeResult.denied();
            }
            throw e;
        }
    }

    private static boolean isDenied(SQLException e) {
        int code = e.getErrorCode();
        // Protocol codes: access denied, database denied, table command denied, privilege required.
        return code == 1044 || code == 1045 || code == 1142 || code == 1227 || code == 1370;
    }

    private static boolean isUnreachable(SQLException e) {
        Throwable current = e;
        while (current != null) {
            if (current instanceof ConnectException
                    || current instanceof SocketTimeoutException
                    || current instanceof NoRouteToHostException) {
                return true;
            }
            current = current.getCause();
        }
        String state = e.getSQLState();
        return state != null && state.startsWith("08");
    }

    private static String jdbcHost(InetAddress address) {
        if (address instanceof Inet6Address) {
            return "[" + address.getHostAddress().replace("%", "%25") + "]";
        }
        return address.getHostAddress();
    }

    static List<InetAddress> nonLoopbackAddresses() throws SocketException {
        List<InetAddress> found = new ArrayList<>();
        Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
        while (ifaces.hasMoreElements()) {
            NetworkInterface iface = ifaces.nextElement();
            if (!iface.isUp()) {
                continue;
            }
            Enumeration<InetAddress> addresses = iface.getInetAddresses();
            while (addresses.hasMoreElements()) {
                InetAddress address = addresses.nextElement();
                if (!address.isLoopbackAddress()) {
                    found.add(address);
                }
            }
        }
        return found;
    }

    static boolean listensBeyondLoopback(int port) throws IOException {
        return listenerExposed(Path.of("/proc/net/tcp"), port, false)
                || listenerExposed(Path.of("/proc/net/tcp6"), port, true);
    }

    private static boolean listenerExposed(Path table, int port, boolean ipv6) throws IOException {
        if (!Files.isRegularFile(table)) {
            return false;
        }
        for (String line : Files.readAllLines(table)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("sl")) {
                continue;
            }
            List<String> fields = WHITESPACE.splitToList(trimmed);
            if (fields.size() < 4) {
                continue;
            }
            List<String> local = COLON.splitToList(fields.get(1));
            if (local.size() != 2) {
                continue;
            }
            int localPort = Integer.parseInt(local.get(1), 16);
            int state = Integer.parseInt(fields.get(3), 16);
            // 0x0A is TCP_LISTEN.
            if (localPort == port && state == 0x0A && !loopbackBind(local.get(0), ipv6)) {
                return true;
            }
        }
        return false;
    }

    private static boolean loopbackBind(String hexAddress, boolean ipv6) {
        if (ipv6) {
            return "00000000000000000000000001000000".equalsIgnoreCase(hexAddress);
        }
        long value = Long.parseLong(hexAddress, 16);
        int firstOctet = (int) (value & 0xff);
        return firstOctet == 127;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static final class ProbeResult {
        final boolean exploited;
        final boolean connected;

        private ProbeResult(boolean exploited, boolean connected) {
            this.exploited = exploited;
            this.connected = connected;
        }

        static ProbeResult exploited() {
            return new ProbeResult(true, true);
        }

        static ProbeResult denied() {
            return new ProbeResult(false, true);
        }

        static ProbeResult unreachable() {
            return new ProbeResult(false, false);
        }
    }
}
