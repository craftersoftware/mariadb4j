/*
 * #%L
 * MariaDB4j
 * %%
 * Copyright (C) 2012 - 2018 the original author or authors.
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

import static com.google.common.truth.Truth.assertWithMessage;

import ch.vorburger.exec.ManagedProcessException;
import ch.vorburger.mariadb4j.utils.DBSingleton;

import org.apache.maven.api.plugin.testing.InjectMojo;
import org.apache.maven.api.plugin.testing.MojoTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A separate TCP client, using only string literals shipped in the plugin classes, must not be able
 * to read or change a database created and loaded by the start goal.
 */
@MojoTest
public class ShippedCredentialAdministratorAccessTest {

    private static final String BUILD_DATABASE = "buildpayload";

    @AfterEach
    void stopDatabase() throws ManagedProcessException {
        DBSingleton.shutdownDB();
    }

    @Test
    @InjectMojo(goal = "start", pom = "src/test/resources/outsider-access/pom.xml")
    public void startGoalDoesNotGrantAdministratorToShippedLiterals(StartMojo mojo)
            throws Exception {
        mojo.execute();

        DB database = DBSingleton.getDB();
        int port = database.getConfiguration().getPort();
        List<String> literals = new ArrayList<>();
        literals.addAll(stringLiterals(AbstractRunMojo.class));
        literals.addAll(stringLiterals(StartMojo.class));
        List<InetAddress> targets = tcpTargets();

        System.out.println("start-goal listen sockets:\n" + listenSockets(port));
        System.out.println("start-goal tcp targets: " + targets);

        List<String> grantedOn = administratorOn(port, targets, literals);
        assertWithMessage(
                        "A string literal shipped in the Maven plugin granted administrator"
                                + " access over TCP to %s",
                        grantedOn)
                .that(grantedOn)
                .isEmpty();
    }

    /**
     * Returns every address that accepted an administrator session. Empty when every shipped
     * literal was rejected.
     */
    private static List<String> administratorOn(
            int port, List<InetAddress> targets, List<String> literals) throws SQLException {
        int rejected = 0;
        List<String> granted = new ArrayList<>();
        for (InetAddress target : targets) {
            String url =
                    "jdbc:mariadb://"
                            + hostLiteral(target)
                            + ":"
                            + port
                            + "/?sslMode=disable&connectTimeout=3000";
            boolean grantedHere = false;
            for (String account : literals) {
                if (grantedHere) {
                    break;
                }
                for (String credential : literals) {
                    try (Connection connection =
                            DriverManager.getConnection(url, account, credential)) {
                        try (Statement statement = connection.createStatement()) {
                            statement.executeUpdate(
                                    "INSERT INTO "
                                            + BUILD_DATABASE
                                            + ".marker (note) VALUES ('outsider')");
                            try (ResultSet rows =
                                    statement.executeQuery(
                                            "SELECT note FROM " + BUILD_DATABASE + ".marker")) {
                                while (rows.next()) {
                                    if ("imported-by-build".equals(rows.getString(1))) {
                                        granted.add(target.getHostAddress());
                                        grantedHere = true;
                                        break;
                                    }
                                }
                            }
                        }
                    } catch (SQLException failure) {
                        rejected++;
                    }
                }
            }
        }
        System.out.println("start-goal rejected tcp attempts: " + rejected);
        System.out.println("start-goal administrator addresses: " + granted);
        return granted;
    }

    private static List<InetAddress> tcpTargets() throws IOException {
        List<InetAddress> targets = new ArrayList<>();
        targets.add(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
        targets.add(
                InetAddress.getByAddress(
                        new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}));
        for (NetworkInterface networkInterface :
                Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!networkInterface.isUp() || networkInterface.isLoopback()) {
                continue;
            }
            for (InetAddress address : Collections.list(networkInterface.getInetAddresses())) {
                if (address.isLoopbackAddress()
                        || address.isAnyLocalAddress()
                        || address.isLinkLocalAddress()
                        || address.isMulticastAddress()) {
                    continue;
                }
                if (address instanceof Inet4Address || address instanceof Inet6Address) {
                    targets.add(address);
                }
            }
        }
        return targets;
    }

    private static String hostLiteral(InetAddress address) {
        String host = address.getHostAddress();
        int scope = host.indexOf('%');
        if (scope >= 0) {
            host = host.substring(0, scope);
        }
        if (address instanceof Inet6Address) {
            return "[" + host + "]";
        }
        return host;
    }

    private static String listenSockets(int port) throws IOException {
        StringBuilder found = new StringBuilder();
        for (String proc : List.of("/proc/net/tcp", "/proc/net/tcp6")) {
            Path path = Path.of(proc);
            if (!Files.isRegularFile(path)) {
                continue;
            }
            for (String line : Files.readAllLines(path, StandardCharsets.US_ASCII)) {
                List<String> fields = whitespaceFields(line);
                if (fields.size() < 4 || !"0A".equals(fields.get(3))) {
                    continue;
                }
                String local = fields.get(1);
                int colon = local.indexOf(':');
                if (colon < 0) {
                    continue;
                }
                int localPort = Integer.parseInt(local.substring(colon + 1), 16);
                if (localPort == port) {
                    found.append(proc)
                            .append(' ')
                            .append(local)
                            .append(' ')
                            .append(decodeAddress(local))
                            .append('\n');
                }
            }
        }
        return found.toString();
    }

    private static List<String> whitespaceFields(String line) {
        List<String> fields = new ArrayList<>();
        int index = 0;
        while (index < line.length()) {
            while (index < line.length() && line.charAt(index) <= ' ') {
                index++;
            }
            int start = index;
            while (index < line.length() && line.charAt(index) > ' ') {
                index++;
            }
            if (start < index) {
                fields.add(line.substring(start, index));
            }
        }
        return fields;
    }

    private static String decodeAddress(String hexAddress) {
        int colon = hexAddress.indexOf(':');
        String ip = hexAddress.substring(0, colon);
        if (ip.length() == 8) {
            int value = (int) Long.parseLong(ip, 16);
            return (value & 0xff)
                    + "."
                    + ((value >> 8) & 0xff)
                    + "."
                    + ((value >> 16) & 0xff)
                    + "."
                    + ((value >> 24) & 0xff);
        }
        return ip;
    }

    static List<String> stringLiterals(Class<?> type) throws IOException {
        String resource = type.getSimpleName() + ".class";
        try (InputStream raw = type.getResourceAsStream(resource)) {
            if (raw == null) {
                throw new IOException("Missing class resource " + resource);
            }
            try (DataInputStream input = new DataInputStream(raw)) {
                if (input.readInt() != 0xCAFEBABE) {
                    throw new IOException("Not a class file: " + resource);
                }
                input.readUnsignedShort();
                input.readUnsignedShort();
                int count = input.readUnsignedShort();
                int[] tags = new int[count];
                int[] refs = new int[count];
                String[] utf8 = new String[count];
                for (int index = 1; index < count; index++) {
                    int tag = input.readUnsignedByte();
                    tags[index] = tag;
                    switch (tag) {
                        case 1 -> utf8[index] = input.readUTF();
                        case 7, 8, 16, 19, 20 -> refs[index] = input.readUnsignedShort();
                        case 15 -> {
                            input.readUnsignedByte();
                            input.readUnsignedShort();
                        }
                        case 3, 4, 9, 10, 11, 12, 17, 18 -> input.readInt();
                        case 5, 6 -> {
                            input.readLong();
                            index++;
                        }
                        default -> throw new IOException("Unknown constant pool tag " + tag);
                    }
                }
                Set<String> literals = new LinkedHashSet<>();
                for (int index = 1; index < count; index++) {
                    if (tags[index] != 8) {
                        continue;
                    }
                    String value = utf8[refs[index]];
                    if (value != null
                            && !value.isEmpty()
                            && value.length() <= 40
                            && value.chars().allMatch(ch -> ch > 0x20 && ch < 0x7f)) {
                        literals.add(value);
                    }
                }
                return List.copyOf(literals);
            }
        }
    }
}
