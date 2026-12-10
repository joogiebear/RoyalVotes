package com.mystipixel.royalvotes.net;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Set;

/**
 * The v1 key pair in {@code rsa/public.key} and {@code rsa/private.key}, with the same names and encoding
 * (base64 of the X.509 / PKCS#8 bytes) as Votifier and NuVotifier, so an existing rsa folder drops in.
 */
public final class RsaKeys {

    private RsaKeys() {
    }

    public static KeyPair loadOrCreate(File folder) throws IOException, GeneralSecurityException {
        File publicFile = new File(folder, "public.key");
        File privateFile = new File(folder, "private.key");
        if (publicFile.isFile() && privateFile.isFile()) {
            KeyFactory factory = KeyFactory.getInstance("RSA");
            PublicKey publicKey = factory.generatePublic(new X509EncodedKeySpec(decode(publicFile)));
            PrivateKey privateKey = factory.generatePrivate(new PKCS8EncodedKeySpec(decode(privateFile)));
            restrictToOwner(privateFile.toPath());
            return new KeyPair(publicKey, privateKey);
        }

        if (!folder.isDirectory() && !folder.mkdirs()) {
            throw new IOException("could not create " + folder);
        }
        // 2048 is what the v1 protocol's fixed 256-byte block implies; a larger key would not fit it.
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        write(publicFile, pair.getPublic().getEncoded());
        writePrivate(privateFile.toPath(), pair.getPrivate().getEncoded());
        return pair;
    }

    /** The public key as vote sites want it pasted: one line of base64. */
    public static String publicKeyText(KeyPair pair) {
        return Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
    }

    private static byte[] decode(File file) throws IOException {
        // MIME decoder: older Votifier builds wrapped the base64 at 76 columns.
        return Base64.getMimeDecoder().decode(Files.readString(file.toPath(), StandardCharsets.UTF_8).trim());
    }

    private static void write(File file, byte[] key) throws IOException {
        Files.writeString(file.toPath(), Base64.getEncoder().encodeToString(key), StandardCharsets.UTF_8);
    }

    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    // Written to a temp file created 600 in the same folder, then moved into place, so the key is never
    // readable by others, even briefly, and a crash mid-write never leaves a truncated private.key.
    private static void writePrivate(Path file, byte[] key) throws IOException {
        byte[] text = Base64.getEncoder().encodeToString(key).getBytes(StandardCharsets.UTF_8);
        Path folder = file.toAbsolutePath().getParent();
        Path temp = posix()
                ? Files.createTempFile(folder, "private.key.", ".tmp",
                        PosixFilePermissions.asFileAttribute(OWNER_ONLY))
                : Files.createTempFile(folder, "private.key.", ".tmp");    // Windows: the folder's ACLs apply
        try {
            Files.write(temp, text, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException notAtomic) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** Tightens a private.key that an older version (or a copied rsa folder) left readable by others. */
    static void restrictToOwner(Path file) {
        if (!posix()) {
            return;
        }
        try {
            if (!Files.getPosixFilePermissions(file).equals(OWNER_ONLY)) {
                Files.setPosixFilePermissions(file, OWNER_ONLY);
            }
        } catch (IOException | UnsupportedOperationException | SecurityException notOurs) {
            // e.g. owned by another user on a shared host: the key still works, it just stays as it was
        }
    }
}
