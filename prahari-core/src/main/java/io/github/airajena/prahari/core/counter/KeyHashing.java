package io.github.airajena.prahari.core.counter;

import com.dynatrace.hash4j.hashing.Hasher64;
import com.dynatrace.hash4j.hashing.Hashing;
import java.nio.ByteBuffer;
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

    /** Stands where other keys have the code of their entity type, so that no part equals another key. */
    private static final byte PAYEE_PART = 0x13;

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

    /**
     * The key of one part of a payee that is split over all shards (03 §14.2). Part {@code i} belongs to shard
     * {@code i}. For that it tries one hash after another, so a different number of shards gives other keys.
     */
    public static long payeePart(String payeeId, int part, int shardCount) {
        byte[] id = payeeId.getBytes(StandardCharsets.UTF_8);
        ByteBuffer input = ByteBuffer.allocate(1 + id.length + 2 * Integer.BYTES);
        input.put(PAYEE_PART).put(id).putInt(part);
        for (int attempt = 0; ; attempt++) {
            long hash = XXH3.hashBytesToLong(
                    input.putInt(input.capacity() - Integer.BYTES, attempt).array());
            if (shardOf(hash, shardCount) == part) {
                return hash;
            }
        }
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
