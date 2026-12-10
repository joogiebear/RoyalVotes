package com.mystipixel.royalvotes.net;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RsaKeysTest {

    private static void assumePosix() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    }

    @Test
    void newPrivateKeyIsReadableByTheOwnerOnly(@TempDir Path dir) throws Exception {
        assumePosix();
        RsaKeys.loadOrCreate(dir.resolve("rsa").toFile());
        assertEquals("rw-------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("rsa/private.key"))));
    }

    @Test
    void creatingTheKeysLeavesNoTempFileBehind(@TempDir Path dir) throws Exception {
        Path rsa = dir.resolve("rsa");
        RsaKeys.loadOrCreate(rsa.toFile());
        try (var files = Files.list(rsa)) {
            assertEquals(List.of("private.key", "public.key"),
                    files.map(file -> file.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void existingWorldReadablePrivateKeyIsTightenedOnLoad(@TempDir Path dir) throws Exception {
        assumePosix();
        Path rsa = dir.resolve("rsa");
        RsaKeys.loadOrCreate(rsa.toFile());
        Path key = rsa.resolve("private.key");
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"));

        RsaKeys.loadOrCreate(rsa.toFile());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(key)));
    }
}
