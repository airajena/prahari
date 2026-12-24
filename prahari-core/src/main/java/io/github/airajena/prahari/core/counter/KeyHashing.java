package io.github.airajena.prahari.core.counter;

import com.dynatrace.hash4j.hashing.Hasher64;
import com.dynatrace.hash4j.hashing.Hashing;
import java.nio.charset.StandardCharsets;

/**
 * Turns entity IDs into 64-bit counter keys.
 *
 * <p>The hash is 64-bit XXH3 with seed 0 over the entity type byte followed by the UTF-8 bytes of
 * the ID. A pair key is the user ID, a zero byte, then the payee ID. Key hashes are stored in the
 * journal and in snapshots, so this function is part of the file format and must never change.
 */
public final class KeyHashing {

    private static final Hasher64 XXH3 = Hashing.xxh3_64();

    private KeyHashing() {}

    public static long user(String userId) {
        return of(EntityType.USER, userId);
    }

    public static long device(String deviceId) {
        return of(EntityType.DEVICE, deviceId);
    }

    public static long payee(String payeeId) {
        return of(EntityType.PAYEE, payeeId);
    }

    public static long pair(String userId, String payeeId) {
        byte[] user = userId.getBytes(StandardCharsets.UTF_8);
        byte[] payee = payeeId.getBytes(StandardCharsets.UTF_8);
        byte[] input = new byte[1 + user.length + 1 + payee.length];
        input[0] = EntityType.PAIR.code();
        System.arraycopy(user, 0, input, 1, user.length);
        input[1 + user.length] = 0;
        System.arraycopy(payee, 0, input, 2 + user.length, payee.length);
        return XXH3.hashBytesToLong(input);
    }

    /** The shard that owns a key. Unsigned, because half of all hashes are negative. */
    public static int shardOf(long keyHash, int shardCount) {
        return (int) Long.remainderUnsigned(keyHash, shardCount);
    }

    private static long of(EntityType type, String id) {
        if (type == EntityType.PAIR) {
            throw new IllegalArgumentException("use pair(userId, payeeId) for pair keys");
        }
        byte[] bytes = id.getBytes(StandardCharsets.UTF_8);
        byte[] input = new byte[1 + bytes.length];
        input[0] = type.code();
        System.arraycopy(bytes, 0, input, 1, bytes.length);
        return XXH3.hashBytesToLong(input);
    }
}
