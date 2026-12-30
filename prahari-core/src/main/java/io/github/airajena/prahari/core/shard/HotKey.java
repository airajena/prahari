package io.github.airajena.prahari.core.shard;

import io.github.airajena.prahari.core.counter.EntityType;

/**
 * A key that many of a shard's messages were about, a short while ago.
 *
 * @param name the user, device or payee ID
 * @param share at least this part of the shard's messages, from 0 to 1
 */
public record HotKey(EntityType entity, String name, double share) {}
