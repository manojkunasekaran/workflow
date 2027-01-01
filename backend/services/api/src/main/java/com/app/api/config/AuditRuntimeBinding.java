package com.app.api.config;

import com.mongodb.ClientSessionOptions;
import com.mongodb.client.MongoClient;
import org.bson.Document;
import org.springframework.data.mongodb.MongoDatabaseFactory;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;

/** Shared operator-mounted stable HMAC key and exact Spring Mongo client/database binding. */
final class AuditRuntimeBinding {
    private AuditRuntimeBinding() {}

    /**
     * Same Spring-managed database and client as application persistence. A session
     * from the actual MongoDatabaseFactory must work on the supplied MongoClient;
     * the driver rejects a session created by another client. Only read-only ping.
     */
    static String verifySameMongo(MongoClient client, MongoDatabaseFactory factory) {
        try {
            String database = factory.getMongoDatabase().getName();
            if (database == null || database.isBlank()) throw unavailable();
            try (var session = factory.getSession(ClientSessionOptions.builder().build())) {
                var reply = client.getDatabase(database).runCommand(session, new Document("ping", 1));
                if (!(reply.get("ok") instanceof Number ok) || ok.doubleValue() != 1.0) throw unavailable();
            }
            return database;
        } catch (RuntimeException failed) {
            throw unavailable();
        }
    }

    /** Read at most one canonical padded Base64 line (32 key bytes, optional final LF). */
    static byte[] readStableAuditKey(String configuredFile) {
        byte[] raw = null, encoded = null, decoded = null, canonical = null;
        try {
            if (configuredFile == null || configuredFile.isBlank()) throw unavailable();
            Path path = Path.of(configuredFile);
            if (!path.isAbsolute()) throw unavailable();
            // Kubernetes/projected container secrets commonly use symlinks. Resolve
            // the operator-controlled mount once, then open only its final regular
            // target without following a replacement symlink. The deployment must
            // protect the mount and all parent directories from untrusted writes.
            Path target = path.toRealPath();
            requirePrivateSecret(target);
            try (var channel = Files.newByteChannel(target, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
                 var input = Channels.newInputStream(channel)) {
                raw = input.readNBytes(46);
            }
            requirePrivateSecret(target);
            int size = raw.length;
            if (size == 45 && raw[44] == '\n') size--;
            if (size != 44) throw unavailable();
            encoded = Arrays.copyOf(raw, size);
            decoded = Base64.getDecoder().decode(encoded);
            canonical = Base64.getEncoder().encode(decoded);
            if (decoded.length != 32 || !MessageDigest.isEqual(encoded, canonical)) throw unavailable();
            boolean nonRepeated = false;
            for (int i = 1; i < decoded.length; i++) if (decoded[i] != decoded[0]) nonRepeated = true;
            if (!nonRepeated) throw unavailable();
            byte[] result = decoded;
            decoded = null; // caller owns and clears this array after the reader clones its key
            return result;
        } catch (IOException | RuntimeException failed) {
            // Never include a key, path or provider exception in startup diagnostics.
            throw unavailable();
        } finally {
            clear(raw); clear(encoded); clear(decoded); clear(canonical);
        }
    }

    private static void requirePrivateSecret(Path target) throws IOException {
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw unavailable();
        var permissions = Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS);
        // Permit owner read and optional owner write; optional read-only application
        // group (e.g. fsGroup). No execute, group write or other-user permissions.
        var allowed = Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ);
        if (!permissions.contains(PosixFilePermission.OWNER_READ) || !allowed.containsAll(permissions))
            throw unavailable();
    }

    private static void clear(byte[] bytes) { if (bytes != null) Arrays.fill(bytes, (byte) 0); }
    private static IllegalStateException unavailable() {
        return new IllegalStateException("Canonical audit runtime binding unavailable");
    }
}
