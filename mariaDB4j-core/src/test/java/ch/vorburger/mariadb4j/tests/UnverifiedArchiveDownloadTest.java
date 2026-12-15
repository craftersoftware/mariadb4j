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

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * A substituted MariaDB or OpenSSL archive fetched by the database binary builds must not be
 * unpacked or executed.
 */
public class UnverifiedArchiveDownloadTest {

    @Test
    @EnabledOnOs(OS.LINUX)
    public void substitutedArchiveIsNotUnpackedOrExecuted() throws Exception {
        Path script =
                Path.of("")
                        .toAbsolutePath()
                        .getParent()
                        .resolve("DBs/src/test/unverified-archive-supply-chain.sh")
                        .normalize();
        if (!Files.isExecutable(script)) {
            throw new IllegalStateException("test script is not executable: " + script);
        }
        Path output = Files.createTempFile("unverified-archive", ".log");
        Process process =
                new ProcessBuilder("bash", script.toString())
                        .redirectErrorStream(true)
                        .redirectOutput(output.toFile())
                        .start();
        boolean finished = process.waitFor(Duration.ofMinutes(3).toMillis(), TimeUnit.MILLISECONDS);
        String logged = Files.readString(output);
        if (!finished) {
            process.destroyForcibly();
            throw new AssertionError("archive substitution test did not finish\n" + logged);
        }
        assertEquals(
                0, process.exitValue(), "substituted archive was unpacked or executed\n" + logged);
    }
}
