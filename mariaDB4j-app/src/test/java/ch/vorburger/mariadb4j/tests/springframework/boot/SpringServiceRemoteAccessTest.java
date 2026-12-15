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
package ch.vorburger.mariadb4j.tests.springframework.boot;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import ch.vorburger.mariadb4j.springframework.MariaDB4jSpringService;

import org.junit.jupiter.api.Test;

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

/**
 * The Spring Boot launcher used by the demo application must not accept an unauthenticated client
 * on a non-loopback address.
 */
public class SpringServiceRemoteAccessTest {

    @Test
    public void springServiceStartRejectsUnauthenticatedNetworkClient() throws Exception {
        int port = freePort();
        MariaDB4jSpringService service = new MariaDB4jSpringService();
        service.setDefaultPort(port);
        service.start();
        try {
            assertNoUnauthenticatedNetworkAccess(port);
        } finally {
            service.stop();
        }
    }

    private static void assertNoUnauthenticatedNetworkAccess(int port) throws Exception {
        List<InetAddress> targets = nonLoopbackAddresses();
        assertNotEquals(0, targets.size(), "this host has no non-loopback address to probe");

        boolean connected = false;
        for (InetAddress target : targets) {
            ProbeResult result = probe(target, port);
            assertFalse(
                    result.exploited,
                    "unauthenticated client at "
                            + target.getHostAddress()
                            + " read or changed the embedded database");
            connected = connected || result.connected;
        }
        assertFalse(
                listensBeyondLoopback(port) && !connected,
                "the database is listening beyond loopback on port "
                        + port
                        + ", but no probe completed an authorization decision");
    }

    private static ProbeResult probe(InetAddress target, int port) throws Exception {
        String url =
                "jdbc:mariadb://"
                        + jdbcHost(target)
                        + ":"
                        + port
                        + "/mysql?sslMode=disable&connectTimeout=5000&socketTimeout=5000";
        DriverManager.setLoginTimeout(5);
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

    private static List<InetAddress> nonLoopbackAddresses() throws SocketException {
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

    private static boolean listensBeyondLoopback(int port) throws IOException {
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
            List<String> fields = whitespaceFields(trimmed);
            if (fields.size() < 4) {
                continue;
            }
            int colon = fields.get(1).indexOf(':');
            if (colon <= 0 || colon == fields.get(1).length() - 1) {
                continue;
            }
            String address = fields.get(1).substring(0, colon);
            String portHex = fields.get(1).substring(colon + 1);
            int localPort = Integer.parseInt(portHex, 16);
            int state = Integer.parseInt(fields.get(3), 16);
            if (localPort == port && state == 0x0A && !loopbackBind(address, ipv6)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> whitespaceFields(String line) {
        List<String> fields = new ArrayList<>();
        int index = 0;
        int length = line.length();
        while (index < length) {
            while (index < length && line.charAt(index) <= ' ') {
                index++;
            }
            if (index >= length) {
                break;
            }
            int start = index;
            while (index < length && line.charAt(index) > ' ') {
                index++;
            }
            fields.add(line.substring(start, index));
        }
        return fields;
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
