package com.example.engine.retouch.core

/**
 * DP-06: the single FNV-1a 64-bit content-hash used by every retouch cache bookkeeping site
 * (mask strokes, cleanup patches, mesh geometry). Five drifted copy-pasted hashers previously
 * disagreed on quantization and seeds; they all now mix through this one primitive, with each
 * caller's quantization factor made an explicit, documented argument.
 *
 * NOT persisted: fingerprints live only in in-memory cache entries, so changing any quantization
 * can at worst cause a one-time cache rebuild.
 */
object RetouchFingerprint {

  /** FNV-1a 64 offset basis. */
  const val OFFSET_BASIS = -3750763034362895579L // 0xCBF29CE484222325
  /** FNV-1a 64 prime. */
  const val PRIME = 1099511628211L

  /** Starts a fresh hasher. */
  fun hasher(): Long = OFFSET_BASIS

  /** Mixes one Int value into the running hash [h] and returns the updated hash. */
  fun mix(h: Long, v: Int): Long = (h xor v.toLong()) * PRIME

  /**
   * Mixes a float at [quantum] resolution (the value is floored to a multiple of 1/[quantum]).
   * The quantization factor is a caller decision, passed explicitly so every site's cache-key
   * semantics are visible in one place instead of being buried in a private lambda.
   */
  fun mixQuantized(h: Long, value: Float, quantum: Float): Long = mix(h, (value * quantum).toInt())

  /** Mixes a string identity (hashCode - stable within a process, cache-only bookkeeping). */
  fun mixString(h: Long, s: String): Long = mix(h, s.hashCode())
}
