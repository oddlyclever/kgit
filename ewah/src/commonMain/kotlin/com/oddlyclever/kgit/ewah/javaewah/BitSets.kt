/*
 * Derived from JavaEWAH (https://github.com/lemire/javaewah), Copyright 2009-2016 Daniel Lemire and the JavaEWAH
 * authors, licensed under the Apache License, Version 2.0. Ported to Kotlin Multiplatform for kgit-ewah; see NOTICE.
 */
package com.oddlyclever.kgit.ewah.javaewah

import com.oddlyclever.kgit.ewah.BitSet as EwahBitSet
import com.oddlyclever.kgit.ewah.MutableBitSet
import com.oddlyclever.kgit.ewah.WordArray
import com.oddlyclever.kgit.ewah.mutableBitSetOf

// The names of JavaEWAH's `datastructure` package, over kgit-ewah's uncompressed bitsets.

/** JavaEWAH's name for [MutableBitSet]. kgit-ewah's own `BitSet` is the read-only view. */
public typealias BitSet = MutableBitSet

/** JavaEWAH's name for [com.oddlyclever.kgit.ewah.ImmutableBitSet]. */
public typealias ImmutableBitSet = com.oddlyclever.kgit.ewah.ImmutableBitSet

/** [MutableBitSet.andAssign]: changes this set. */
public fun MutableBitSet.and(bs: WordArray): Unit = andAssign(bs)

/** [MutableBitSet.orAssign]: changes this set. */
public fun MutableBitSet.or(bs: WordArray): Unit = orAssign(bs)

/** [MutableBitSet.xorAssign]: changes this set. */
public fun MutableBitSet.xor(bs: WordArray): Unit = xorAssign(bs)

/** [MutableBitSet.andNotAssign]: changes this set. */
public fun MutableBitSet.andNot(bs: WordArray): Unit = andNotAssign(bs)

/** [MutableBitSet.clear] of one bit. */
public fun MutableBitSet.unset(i: Int): Unit = clear(i)

/** [MutableBitSet.copy]. */
public fun MutableBitSet.clone(): MutableBitSet = copy()

/** `BitSet.cardinality`. */
public fun EwahBitSet.cardinality(): Int = cardinality

/** `BitSet.sizeInBits`: how many bits its words have room for. */
public fun EwahBitSet.size(): Int = sizeInBits

/** `BitSet.isEmpty`. */
public fun EwahBitSet.empty(): Boolean = isEmpty()

/** `BitSet.iterator`: the set bits, ascending. */
public fun EwahBitSet.intIterator(): IntIterator = iterator()

/** `BitSet.unsetIterator`: the unset bits, ascending. */
public fun EwahBitSet.unsetIntIterator(): IntIterator = unsetIterator()

/** `BitSet.andCardinality`. */
public fun EwahBitSet.andcardinality(bs: WordArray): Int = andCardinality(bs)

/** `BitSet.orCardinality`. */
public fun EwahBitSet.orcardinality(bs: WordArray): Int = orCardinality(bs)

/** `BitSet.xorCardinality`. */
public fun EwahBitSet.xorcardinality(bs: WordArray): Int = xorCardinality(bs)

/** `BitSet.andNotCardinality`. */
public fun EwahBitSet.andNotcardinality(bs: WordArray): Int = andNotCardinality(bs)

/** JavaEWAH's static `bitmapOf`: a bitset with [setBits] set. */
public fun MutableBitSet.Companion.bitmapOf(vararg setBits: Int): MutableBitSet = mutableBitSetOf(*setBits)
