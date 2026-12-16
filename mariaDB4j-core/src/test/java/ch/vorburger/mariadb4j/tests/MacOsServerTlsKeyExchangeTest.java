/*
 * #%L
 * MariaDB4j
 * %%
 * Copyright (C) 2014 Michael Vorburger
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

import ch.vorburger.mariadb4j.DBConfiguration;
import ch.vorburger.mariadb4j.DBConfiguration.Executable;
import ch.vorburger.mariadb4j.DBConfigurationBuilder;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The macOS database package is unpacked and executed as-is. Its TLS listeners must offer a hybrid
 * post-quantum key-exchange group. A handshake that can only use classical groups lets someone who
 * recorded the session decrypt the queries and results later.
 */
public class MacOsServerTlsKeyExchangeTest {

    /**
     * Names OpenSSL compiles into the default TLS group list when a hybrid ML-KEM group is offered.
     * MariaDB creates the server context with {@code SSL_CTX_new} and does not replace that list.
     */
    private static final String[] HYBRID_GROUP_NAMES = {
        "X25519MLKEM768", "SecP256r1MLKEM768", "SecP384r1MLKEM1024"
    };

    /**
     * Parameter name of the ML-KEM-768 implementation linked into OpenSSL when that KEM is built.
     */
    private static final String ML_KEM_768 = "ML-KEM-768";

    @Test
    public void packagedMacOsTlsBinariesOfferHybridKeyExchange() throws IOException {
        DBConfigurationBuilder builder = DBConfigurationBuilder.newBuilder();
        builder.setOS("osx");
        builder.setDatabaseVersion("mariadb-12.3.4");
        DBConfiguration config = builder.build();

        String classpathLocation = config.getBinariesClassPathLocation();
        assertThat(classpathLocation).endsWith("/osx");
        assertThat(config.getExecutable(Executable.Server).getName()).isEqualTo("mariadbd");

        Path packagedBin = macOsResourceRoot().resolve(classpathLocation).resolve("bin");
        assertWithMessage("macOS server package that DB.unpackEmbeddedDb extracts: %s", packagedBin)
                .that(Files.isDirectory(packagedBin))
                .isTrue();

        List<String> tlsBinaries = new ArrayList<>();
        List<String> classicalOnly = new ArrayList<>();
        try (var entries = Files.newDirectoryStream(packagedBin)) {
            for (Path binary : entries) {
                if (!Files.isRegularFile(binary)) {
                    continue;
                }
                byte[] bytes = Files.readAllBytes(binary);
                if (!linksOpenSsl(bytes)) {
                    continue;
                }
                String name = binary.getFileName().toString();
                tlsBinaries.add(name);
                if (!offersHybridKeyExchange(bytes)) {
                    classicalOnly.add(name);
                }
            }
        }

        assertThat(tlsBinaries).containsAtLeast("mariadbd", "mariadb", "mariadb-dump");
        assertWithMessage(
                        "These macOS binaries are unpacked and executed by MariaDB4j. Their TLS"
                                + " stack has no hybrid post-quantum group and no ML-KEM"
                                + " implementation, so a handshake uses only classical key exchange"
                                + " and a recorded session can be decrypted later: %s",
                        classicalOnly)
                .that(classicalOnly)
                .isEmpty();
    }

    private static boolean offersHybridKeyExchange(byte[] bytes) {
        boolean hybridGroup = false;
        for (String group : HYBRID_GROUP_NAMES) {
            if (contains(bytes, group)) {
                hybridGroup = true;
                break;
            }
        }
        return hybridGroup && contains(bytes, ML_KEM_768);
    }

    private static Path macOsResourceRoot() {
        Path cwd = Path.of("").toAbsolutePath();
        Path[] candidates = {
            cwd.resolve("DBs/mariaDB4j-db-mac64-12.3.4/src/main/resources"),
            cwd.resolve("../DBs/mariaDB4j-db-mac64-12.3.4/src/main/resources")
        };
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                return candidate.normalize();
            }
        }
        throw new IllegalStateException(
                "Could not find the packaged macOS database resources from " + cwd);
    }

    /**
     * True when the binary embeds an OpenSSL version banner, not just help text that mentions it.
     */
    private static boolean linksOpenSsl(byte[] bytes) {
        byte[] marker = "OpenSSL ".getBytes(StandardCharsets.US_ASCII);
        outer:
        for (int i = 0; i <= bytes.length - marker.length - 1; i++) {
            for (int j = 0; j < marker.length; j++) {
                if (bytes[i + j] != marker[j]) {
                    continue outer;
                }
            }
            if (bytes[i + marker.length] >= '0' && bytes[i + marker.length] <= '9') {
                return true;
            }
        }
        return false;
    }

    private static boolean contains(byte[] haystack, String needle) {
        byte[] needleBytes = needle.getBytes(StandardCharsets.US_ASCII);
        outer:
        for (int i = 0; i <= haystack.length - needleBytes.length; i++) {
            for (int j = 0; j < needleBytes.length; j++) {
                if (haystack[i + j] != needleBytes[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
