/*
 * #%L
 * mariaDB4j (all-in-one artifact)
 * %%
 * Copyright (C) 2012 - 2017 Michael Vorburger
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

import ch.vorburger.exec.ManagedProcess;
import ch.vorburger.exec.ManagedProcessException;
import ch.vorburger.mariadb4j.DB;
import ch.vorburger.mariadb4j.DBConfigurationBuilder;

import org.apache.commons.io.FileUtils;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Database names passed to the public dump helpers are schema identifiers. A name that is also a
 * dump-client switch must not cause the client to read any schema other than that literal name.
 */
public class DatabaseDumpNameArgumentInjectionTest {

    private static final String DUMP_ACCOUNT = "root";
    private static final String VAULT = "vault";
    private static final String PRIVATE_ROW = "private-dump-marker-9f3c";
    private static final long DUMP_TIMEOUT_MS = 60_000L;

    private static DB db;

    @BeforeClass
    public static void startDatabase() throws Exception {
        DBConfigurationBuilder config = DBConfigurationBuilder.newBuilder();
        config.setPort(0);
        db = DB.newEmbeddedDB(config.build());
        db.start();
        db.run("CREATE DATABASE " + VAULT + ";");
        db.run("CREATE TABLE " + VAULT + ".secrets (secret_value VARCHAR(100));");
        db.run("INSERT INTO " + VAULT + ".secrets (secret_value) VALUES ('" + PRIVATE_ROW + "');");
    }

    @AfterClass
    public static void stopDatabase() throws ManagedProcessException {
        if (db != null) {
            db.stop();
        }
    }

    @Test
    public void ordinaryDatabaseNameDumpsThatDatabase() throws Exception {
        String body = dump(false, VAULT);
        assertThat(body).contains(PRIVATE_ROW);
    }

    @Test
    public void dumpSqlDoesNotExportOtherDatabasesWhenNameIsALongOption() throws Exception {
        assertNameIsNotAClientSwitch(false, "--all-databases");
    }

    @Test
    public void dumpXmlDoesNotExportOtherDatabasesWhenNameIsALongOption() throws Exception {
        assertNameIsNotAClientSwitch(true, "--all-databases");
    }

    @Test
    public void dumpSqlDoesNotExportOtherDatabasesWhenNameIsAShortOption() throws Exception {
        assertNameIsNotAClientSwitch(false, "-A");
    }

    @Test
    public void dumpXmlDoesNotExportOtherDatabasesWhenNameIsAShortOption() throws Exception {
        assertNameIsNotAClientSwitch(true, "-A");
    }

    @Test
    public void dumpSqlDoesNotWriteAResultFileNamedByTheDatabaseName() throws Exception {
        assertResultFileOptionDoesNotWrite(false);
    }

    @Test
    public void dumpXmlDoesNotWriteAResultFileNamedByTheDatabaseName() throws Exception {
        assertResultFileOptionDoesNotWrite(true);
    }

    private static void assertResultFileOptionDoesNotWrite(boolean xml) throws Exception {
        Path result = Files.createTempFile("dump-result", ".sql");
        Files.delete(result);
        String databaseName = "--result-file=" + result.toAbsolutePath();
        assertThat(databaseName).doesNotContain(" ");
        try {
            dump(xml, databaseName);
            String copied = Files.exists(result) ? Files.readString(result) : "";
            assertWithMessage(
                            "The dump client treated database name %s as --result-file",
                            databaseName)
                    .that(copied)
                    .doesNotContain(PRIVATE_ROW);
            assertWithMessage(
                            "The dump client created %s for database name %s", result, databaseName)
                    .that(Files.exists(result))
                    .isFalse();
        } finally {
            Files.deleteIfExists(result);
        }
    }

    private static void assertNameIsNotAClientSwitch(boolean xml, String databaseName)
            throws Exception {
        String body = dump(xml, databaseName);
        assertWithMessage(
                        "The dump client treated database name %s as an option and wrote other schemas",
                        databaseName)
                .that(body)
                .doesNotContain(PRIVATE_ROW);
    }

    /**
     * Returns the dump body. A refusal, a client error, or an empty file satisfies the caller when
     * the body does not contain another schema's rows.
     */
    private static String dump(boolean xml, String databaseName) throws Exception {
        File output = File.createTempFile(xml ? "dumpxml" : "dumpsql", xml ? ".xml" : ".sql");
        output.deleteOnExit();
        ManagedProcess process = null;
        try {
            process =
                    xml
                            ? db.dumpXML(output, databaseName, DUMP_ACCOUNT, null)
                            : db.dumpSQL(output, databaseName, DUMP_ACCOUNT, null);
            process.start();
            process.waitForExitMaxMsOrDestroy(DUMP_TIMEOUT_MS);
        } catch (Exception exception) {
            if (process != null && process.isAlive()) {
                process.destroy();
            }
        }
        if (!output.isFile()) {
            return "";
        }
        return FileUtils.readFileToString(output, StandardCharsets.UTF_8);
    }
}
