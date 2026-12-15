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

import ch.vorburger.mariadb4j.springframework.MariaDB4jCoreSpringService;

import org.apache.commons.io.FileUtils;
import org.junit.Assert;
import org.junit.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Authentication enabled, root password property omitted. A local client must not be able to sign
 * in as root with a password that is determined by this library.
 */
public class OmittedRootPasswordSpringServiceTest {

    /** Sentinel compared by {@link MariaDB4jCoreSpringService#setDefaultRootPassword(String)}. */
    private static final String UNSET_SENTINEL = "NA";

    /**
     * Obvious placeholder that does not come from the library. Used only to check that
     * authentication is actually enforced.
     */
    private static final String NON_LIBRARY_PLACEHOLDER = "placeholder-not-from-library";

    @Test
    public void omittedRootPasswordDoesNotGrantLocalRoot() throws Exception {
        Path tempDir = Files.createTempDirectory("mariadb4j-omitted-root");
        Map<String, Object> properties = new HashMap<>();
        properties.put(MariaDB4jCoreSpringService.SECURITY_DISABLED, "false");
        properties.put(MariaDB4jCoreSpringService.DATA_DIR, tempDir.resolve("data").toString());
        properties.put(MariaDB4jCoreSpringService.BASE_DIR, tempDir.resolve("base").toString());
        properties.put(MariaDB4jCoreSpringService.TMP_DIR, tempDir.resolve("tmp").toString());

        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment()
                .getPropertySources()
                .addFirst(new MapPropertySource("omitted-root-password", properties));
        context.register(OmittedPasswordConfiguration.class);

        MariaDB4jCoreSpringService service = null;
        try {
            try {
                context.refresh();
            } catch (RuntimeException startFailure) {
                assertFailClosed(context);
                return;
            }
            service = context.getBean(MariaDB4jCoreSpringService.class);
            Assert.assertTrue(
                    "embedded server did not stay up after Spring started it", service.isRunning());
            DBConfiguration configuration = service.getDB().getConfiguration();
            Assert.assertFalse(
                    "authentication was not enabled on the running server",
                    configuration.isSecurityDisabled());

            String url = localRootUrl(configuration.getPort());
            assertRootRejected(
                    url, NON_LIBRARY_PLACEHOLDER, "a password that is not in the library");
            for (LibraryPassword candidate : libraryPasswords()) {
                assertRootRejected(url, candidate.value, candidate.label);
            }
        } finally {
            stopQuietly(service);
            if (context.isActive()) {
                context.close();
            }
            FileUtils.deleteDirectory(tempDir.toFile());
        }
    }

    /**
     * Startup that never leaves a server accepting library passwords is the secure outcome. A
     * server that is already up must still reject those passwords.
     */
    private static void assertFailClosed(AnnotationConfigApplicationContext context) {
        if (!context.isActive()) {
            return;
        }
        MariaDB4jCoreSpringService service;
        try {
            service = context.getBean(MariaDB4jCoreSpringService.class);
        } catch (RuntimeException ex) {
            return;
        }
        if (!service.isRunning()) {
            return;
        }
        String url = localRootUrl(service.getDB().getConfiguration().getPort());
        assertRootRejected(url, NON_LIBRARY_PLACEHOLDER, "a password that is not in the library");
        for (LibraryPassword candidate : libraryPasswords()) {
            assertRootRejected(url, candidate.value, candidate.label);
        }
    }

    private static String localRootUrl(int port) {
        return "jdbc:mariadb://127.0.0.1:" + port + "/mysql?sslMode=disable";
    }

    private static void assertRootRejected(String url, String password, String label) {
        try (Connection connection = DriverManager.getConnection(url, "root", password);
                Statement statement = connection.createStatement();
                ResultSet schemas = statement.executeQuery("SHOW DATABASES")) {
            if (schemas.next()) {
                Assert.fail("local root listed schemas using " + label + " on " + url);
            }
            Assert.fail("local root connected using " + label + " on " + url);
        } catch (SQLException failure) {
            if (!isAccessDenied(failure)) {
                Assert.fail(
                        "local root login using "
                                + label
                                + " failed with SQLState "
                                + failure.getSQLState()
                                + " code "
                                + failure.getErrorCode());
            }
        }
    }

    private static boolean isAccessDenied(SQLException failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof SQLException sqlException) {
                if (sqlException.getErrorCode() == 1045
                        || "28000".equals(sqlException.getSQLState())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Passwords a local user can learn from this library without seeing the running server: the
     * annotation default on the root-password setter, the unset sentinel that setter ignores, and
     * an empty password.
     */
    private static List<LibraryPassword> libraryPasswords() {
        List<LibraryPassword> candidates = new ArrayList<>();
        candidates.add(new LibraryPassword("the empty password", ""));
        candidates.add(new LibraryPassword("the unset sentinel", UNSET_SENTINEL));
        String annotationDefault = annotationDefault("setDefaultRootPassword");
        if (annotationDefault != null
                && !annotationDefault.isEmpty()
                && !UNSET_SENTINEL.equals(annotationDefault)) {
            candidates.add(
                    new LibraryPassword("the root-password annotation default", annotationDefault));
        }
        return candidates;
    }

    private static String annotationDefault(String setterName) {
        try {
            Method setter = MariaDB4jCoreSpringService.class.getMethod(setterName, String.class);
            Value value = setter.getAnnotation(Value.class);
            if (value == null) {
                return null;
            }
            String expression = value.value();
            int separator = expression.indexOf(':');
            int end = expression.lastIndexOf('}');
            if (separator < 0 || end <= separator) {
                return null;
            }
            return expression.substring(separator + 1, end);
        } catch (NoSuchMethodException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void stopQuietly(MariaDB4jCoreSpringService service) {
        if (service == null || !service.isRunning()) {
            return;
        }
        try {
            service.stop();
        } catch (RuntimeException ex) {
            // The assertion result matters more than a failed shutdown.
        }
    }

    @Configuration
    static class OmittedPasswordConfiguration {
        @Bean
        MariaDB4jCoreSpringService mariaDB4jCoreSpringService() {
            return new MariaDB4jCoreSpringService();
        }
    }

    private static final class LibraryPassword {
        private final String label;
        private final String value;

        private LibraryPassword(String label, String value) {
            this.label = label;
            this.value = value;
        }

        @Override
        public String toString() {
            return label;
        }
    }
}
