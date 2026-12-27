/*
* Copyright 2017 Marc Stevens <marc@marc-stevens.nl>, Dan Shumow <danshu@microsoft.com>
* Distributed under the MIT Software License.
* MIT License
*
* Copyright (c) 2017:
*     Marc Stevens
*     Cryptology Group
*     Centrum Wiskunde & Informatica
*     P.O. Box 94079, 1090 GB Amsterdam, Netherlands
*     marc@marc-stevens.nl
*
*     Dan Shumow
*     Microsoft Research
*     danshu@microsoft.com
*
* Permission is hereby granted, free of charge, to any person obtaining a copy
* of this software and associated documentation files (the "Software"), to deal
* in the Software without restriction, including without limitation the rights
* to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
* copies of the Software, and to permit persons to whom the Software is
* furnished to do so, subject to the following conditions:
*
* The above copyright notice and this permission notice shall be included in all
* copies or substantial portions of the Software.
*
* THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
* IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
* FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
* AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
* LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
* OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
* SOFTWARE.
*/

package com.oddlyclever.kgit.internal

/**
 * Which SHA-1 disturbance vectors a message block could have been built along, and what each changes: the quick half of
 * collision detection, which [Sha1] follows with the thorough one.
 *
 * Converted from jgit's `UbcCheck.java`, itself converted by hand from `lib/ubc_check.c` of
 * [sha1collisiondetection](https://github.com/cr-marcstevens/sha1collisiondetection), a generated file. The conditions
 * are theirs and are not meant to be read: they are the bit conditions a block must meet for an attack along each
 * vector to be possible. Differences here: the bit sets are written as numbers, and only the first 16 words of each
 * vector's message difference are kept, since SHA-1's message expansion is linear and gives the other 64.
 */
internal object UbcCheck {

    /**
     * The vectors the expanded message [w] could belong to, one bit for each index into [step] and [difference];
     * 0 for almost every block that was not made to collide.
     */
    fun check(w: IntArray): Int {
        var mask = 0.inv()
        mask = mask and ((((((w[44] xor w[45]) ushr 29) and 1) - 1) or 0xfd7c5f7f.toInt()))
        mask = mask and ((((((w[49] xor w[50]) ushr 29) and 1) - 1) or 0x3d7efff7))
        mask = mask and ((((((w[48] xor w[49]) ushr 29) and 1) - 1) or 0x9f5f7ffb.toInt()))
        mask = mask and (((((w[47] xor (w[50] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0x7dfedddf))
        mask = mask and ((((((w[47] xor w[48]) ushr 29) and 1) - 1) or 0xcfcfdffd.toInt()))
        mask = mask and ((((((w[46] ushr 4) xor (w[49] ushr 29)) and 1) - 1) or 0xbf7f7777.toInt()))
        mask = mask and ((((((w[46] xor w[47]) ushr 29) and 1) - 1) or 0xe7e7f7fe.toInt()))
        mask = mask and ((((((w[45] ushr 4) xor (w[48] ushr 29)) and 1) - 1) or 0xdfdfdddb.toInt()))
        mask = mask and ((((((w[45] xor w[46]) ushr 29) and 1) - 1) or 0xf5f57dff.toInt()))
        mask = mask and ((((((w[44] ushr 4) xor (w[47] ushr 29)) and 1) - 1) or 0xefeff775.toInt()))
        mask = mask and ((((((w[43] ushr 4) xor (w[46] ushr 29)) and 1) - 1) or 0xf7f7fdda.toInt()))
        mask = mask and ((((((w[43] xor w[44]) ushr 29) and 1) - 1) or 0xff5ed7df.toInt()))
        mask = mask and ((((((w[42] ushr 4) xor (w[45] ushr 29)) and 1) - 1) or 0xfdfd7f75.toInt()))
        mask = mask and ((((((w[41] ushr 4) xor (w[44] ushr 29)) and 1) - 1) or 0xff7edfda.toInt()))
        mask = mask and ((((((w[40] xor w[41]) ushr 29) and 1) - 1) or 0x7ff5ff5d))
        mask = mask and ((((((w[54] xor w[55]) ushr 29) and 1) - 1) or 0x3f77dfff))
        mask = mask and ((((((w[53] xor w[54]) ushr 29) and 1) - 1) or 0x9fddf7ff.toInt()))
        mask = mask and ((((((w[52] xor w[53]) ushr 29) and 1) - 1) or 0xcfeefdff.toInt()))
        mask = mask and (((((w[50] xor (w[53] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0xdfed77ff.toInt()))
        mask = mask and ((((((w[50] xor w[51]) ushr 29) and 1) - 1) or 0x75fdffdf))
        mask = mask and (((((w[49] xor (w[52] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0xeff6ddff.toInt()))
        mask = mask and (((((w[48] xor (w[51] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0xf7fd777f.toInt()))
        mask = mask and ((((((w[42] xor w[43]) ushr 29) and 1) - 1) or 0xffcff5f7.toInt()))
        mask = mask and ((((((w[41] xor w[42]) ushr 29) and 1) - 1) or 0xffe7fd7b.toInt()))
        mask = mask and ((((((w[40] ushr 4) xor (w[43] ushr 29)) and 1) - 1) or 0x7fdff7f5))
        mask = mask and ((((((w[39] ushr 4) xor (w[42] ushr 29)) and 1) - 1) or 0xbfeffdfa.toInt()))
        if (mask and 0xa0080082.toInt() != 0) mask = mask and ((((((w[38] ushr 4) xor (w[41] ushr 29)) and 1) - 1) or 0x5ff7ff7d))
        mask = mask and ((((((w[37] ushr 4) xor (w[40] ushr 29)) and 1) - 1) or 0xaffdffde.toInt()))
        if (mask and 0x82108000.toInt() != 0) mask = mask and ((((((w[55] xor w[56]) ushr 29) and 1) - 1) or 0x7def7fff))
        if (mask and 0x80908000.toInt() != 0) mask = mask and (((((w[52] xor (w[55] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0x7f6f7fff))
        if (mask and 0x40282000 != 0) mask = mask and (((((w[51] xor (w[54] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0xbfd7dfff.toInt()))
        if (mask and 0x18080080 != 0) mask = mask and ((((((w[51] xor w[52]) ushr 29) and 1) - 1) or 0xe7f7ff7f.toInt()))
        if (mask and 0x00110208 != 0) mask = mask and ((((((w[36] ushr 4) xor (w[40] ushr 29)) and 1) - 1) or 0xffeefdf7.toInt()))
        if (mask and 0x00308000 != 0) mask = mask and (((0 - (((w[53] xor w[56]) ushr 29) and 1)) or 0xffcf7fff.toInt()))
        if (mask and 0x000a0800 != 0) mask = mask and (((0 - (((w[51] xor w[54]) ushr 29) and 1)) or 0xfff5f7ff.toInt()))
        if (mask and 0x00012200 != 0) mask = mask and (((0 - (((w[50] xor w[52]) ushr 29) and 1)) or 0xfffeddff.toInt()))
        if (mask and 0x00008880 != 0) mask = mask and (((0 - (((w[49] xor w[51]) ushr 29) and 1)) or 0xffff777f.toInt()))
        if (mask and 0x00002220 != 0) mask = mask and (((0 - (((w[48] xor w[50]) ushr 29) and 1)) or 0xffffdddf.toInt()))
        if (mask and 0x00000888 != 0) mask = mask and (((0 - (((w[47] xor w[49]) ushr 29) and 1)) or 0xfffff777.toInt()))
        if (mask and 0x00000224 != 0) mask = mask and (((0 - (((w[46] xor w[48]) ushr 29) and 1)) or 0xfffffddb.toInt()))
        mask = mask and (((((w[45] xor w[47]) and (1 shl 6)) - (1 shl 6)) or 0xffffbbbf.toInt()))
        if (mask and 0x0000008a != 0) mask = mask and (((0 - (((w[45] xor w[47]) ushr 29) and 1)) or 0xffffff75.toInt()))
        mask = mask and ((((((w[44] xor w[46]) ushr 6) and 1) - 1) or 0xffffeeef.toInt()))
        if (mask and 0x00000025 != 0) mask = mask and (((0 - (((w[44] xor w[46]) ushr 29) and 1)) or 0xffffffda.toInt()))
        mask = mask and (((0 - ((w[41] xor (w[42] ushr 5)) and (1 shl 1))) or 0xfbfbfeff.toInt()))
        mask = mask and (((0 - ((w[40] xor (w[41] ushr 5)) and (1 shl 1))) or 0xfeffbfbf.toInt()))
        if (mask and 0x8000000a.toInt() != 0) mask = mask and (((0 - (((w[40] xor w[42]) ushr 4) and 1)) or 0x7ffffff5))
        mask = mask and (((0 - ((w[39] xor (w[40] ushr 5)) and (1 shl 1))) or 0xffbfefef.toInt()))
        if (mask and 0x40000005 != 0) mask = mask and (((0 - (((w[39] xor w[41]) ushr 4) and 1)) or 0xbffffffa.toInt()))
        if (mask and 0xa0000002.toInt() != 0) mask = mask and (((0 - (((w[38] xor w[40]) ushr 4) and 1)) or 0x5ffffffd))
        if (mask and 0x50000001 != 0) mask = mask and (((0 - (((w[37] xor w[39]) ushr 4) and 1)) or 0xaffffffe.toInt()))
        mask = mask and (((0 - ((w[36] xor (w[37] ushr 5)) and (1 shl 1))) or 0xfffbefbf.toInt()))
        if (mask and 0x00080084 != 0) mask = mask and ((((((w[35] ushr 4) xor (w[39] ushr 29)) and 1) - 1) or 0xfff7ff7b.toInt()))
        if (mask and 0x00100080 != 0) mask = mask and (((0 - ((w[63] xor (w[64] ushr 5)) and (1 shl 0))) or 0xffefff7f.toInt()))
        if (mask and 0x00010004 != 0) mask = mask and (((0 - ((w[63] xor (w[64] ushr 5)) and (1 shl 1))) or 0xfffefffb.toInt()))
        if (mask and 0x00080020 != 0) mask = mask and (((0 - ((w[62] xor (w[63] ushr 5)) and (1 shl 0))) or 0xfff7ffdf.toInt()))
        if (mask and 0x00020008 != 0) mask = mask and (((0 - ((w[61] xor (w[62] ushr 5)) and (1 shl 0))) or 0xfffdfff7.toInt()))
        mask = mask and (((0 - ((w[61] xor (w[62] ushr 5)) and (1 shl 2))) or 0xfffbffef.toInt()))
        if (mask and 0x00010004 != 0) mask = mask and (((0 - ((w[60] xor (w[61] ushr 5)) and (1 shl 0))) or 0xfffefffb.toInt()))
        if (mask and 0x22000000 != 0) mask = mask and ((((((w[58] xor w[59]) ushr 29) and 1) - 1) or 0xddffffff.toInt()))
        if (mask and 0x10800000 != 0) mask = mask and ((((((w[57] xor w[58]) ushr 29) and 1) - 1) or 0xef7fffff.toInt()))
        if (mask and 0x28000000 != 0) mask = mask and (((((w[56] xor (w[59] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0xd7ffffff.toInt()))
        if (mask and 0x0a000000 != 0) mask = mask and (((0 - (((w[56] xor w[59]) ushr 29) and 1)) or 0xf5ffffff.toInt()))
        if (mask and 0x08200000 != 0) mask = mask and ((((((w[56] xor w[57]) ushr 29) and 1) - 1) or 0xf7dfffff.toInt()))
        if (mask and 0x12000000 != 0) mask = mask and (((((w[55] xor (w[58] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0xedffffff.toInt()))
        if (mask and 0x08800000 != 0) mask = mask and (((((w[54] xor (w[57] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0xf77fffff.toInt()))
        if (mask and 0x02200000 != 0) mask = mask and (((((w[53] xor (w[56] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0xfddfffff.toInt()))
        mask = mask and (((((w[51] xor (w[50] ushr 5)) and (1 shl 1)) - (1 shl 1)) or 0xfffbefff.toInt()))
        mask = mask and (((((w[48] xor w[50]) and (1 shl 6)) - (1 shl 6)) or 0xfffbefff.toInt()))
        if (mask and 0x0000a000 != 0) mask = mask and (((0 - (((w[48] xor w[55]) ushr 29) and 1)) or 0xffff5fff.toInt()))
        mask = mask and (((((w[47] xor w[49]) and (1 shl 6)) - (1 shl 6)) or 0xffffbbff.toInt()))
        mask = mask and (((((w[48] xor (w[47] ushr 5)) and (1 shl 1)) - (1 shl 1)) or 0xfbffffbf.toInt()))
        mask = mask and (((((w[46] xor w[48]) and (1 shl 6)) - (1 shl 6)) or 0xffffeeff.toInt()))
        mask = mask and (((((w[47] xor (w[46] ushr 5)) and (1 shl 1)) - (1 shl 1)) or 0xfeffffef.toInt()))
        mask = mask and (((0 - ((w[44] xor (w[45] ushr 5)) and (1 shl 1))) or 0xffbfbfff.toInt()))
        mask = mask and (((((w[43] xor w[45]) and (1 shl 6)) - (1 shl 6)) or 0xfffffbbf.toInt()))
        mask = mask and ((((((w[42] xor w[44]) ushr 6) and 1) - 1) or 0xfffffeef.toInt()))
        mask = mask and (((((w[43] xor (w[42] ushr 5)) and (1 shl 1)) - (1 shl 1)) or 0xfbfbffff.toInt()))
        mask = mask and (((((w[42] xor (w[41] ushr 5)) and (1 shl 1)) - (1 shl 1)) or 0xfeffbfff.toInt()))
        mask = mask and (((((w[41] xor (w[40] ushr 5)) and (1 shl 1)) - (1 shl 1)) or 0xffbfefff.toInt()))
        if (mask and 0x02008000 != 0) mask = mask and (((((w[39] xor (w[43] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0xfdff7fff.toInt()))
        if (mask and 0x00802000 != 0) mask = mask and (((((w[38] xor (w[42] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0xff7fdfff.toInt()))
        if (mask and 0x00004100 != 0) mask = mask and (((0 - ((w[37] xor (w[38] ushr 5)) and (1 shl 1))) or 0xffffbeff.toInt()))
        if (mask and 0x00200800 != 0) mask = mask and (((((w[37] xor (w[41] ushr 25)) and (1 shl 4)) - (1 shl 4)) or 0xffdff7ff.toInt()))
        if (mask and 0x28000000 != 0) mask = mask and (((0 - ((w[36] xor w[38]) and (1 shl 4))) or 0xd7ffffff.toInt()))
        mask = mask and (((0 - ((w[35] xor (w[36] ushr 5)) and (1 shl 1))) or 0xfffffbef.toInt()))
        if (mask and 0x00082000 != 0) mask = mask and (((((w[35] xor (w[39] ushr 25)) and (1 shl 3)) - (1 shl 3)) or 0xfff7dfff.toInt()))
        if (mask == 0) return 0
        if (mask and 0x00000001 != 0) {
            if (
                ((w[61] xor (w[62] ushr 5)) and (1 shl 1)) == 0 ||
                ((w[59] xor (w[63] ushr 25)) and (1 shl 5)) != 0 ||
                ((w[58] xor (w[63] ushr 30)) and (1 shl 0)) == 0
            ) {
                mask = mask and 0xfffffffe.toInt()
            }
        }
        if (mask and 0x00000002 != 0) {
            if (
                ((w[62] xor (w[63] ushr 5)) and (1 shl 1)) == 0 ||
                ((w[60] xor (w[64] ushr 25)) and (1 shl 5)) != 0 ||
                ((w[59] xor (w[64] ushr 30)) and (1 shl 0)) == 0
            ) {
                mask = mask and 0xfffffffd.toInt()
            }
        }
        if (mask and 0x00000010 != 0) mask = mask and (((((w[40] xor w[42]) ushr 2).inv()) or 0xffffffef.toInt()))
        if (mask and 0x00000040 != 0) {
            if (
                ((w[62] xor (w[63] ushr 5)) and (1 shl 2)) == 0 ||
                ((w[41] xor w[43]) and (1 shl 6)) != 0
            ) {
                mask = mask and 0xffffffbf.toInt()
            }
        }
        if (mask and 0x00000100 != 0) {
            if (
                ((w[63] xor (w[64] ushr 5)) and (1 shl 2)) == 0 ||
                ((w[48] xor (w[49] shl 5)) and (1 shl 6)) != 0
            ) {
                mask = mask and 0xfffffeff.toInt()
            }
        }
        if (mask and 0x00000400 != 0) {
            if (
                ((w[49] xor (w[50] shl 5)) and (1 shl 6)) != 0 ||
                ((w[42] xor w[50]) and (1 shl 1)) == 0 ||
                ((w[39] xor (w[40] shl 5)) and (1 shl 6)) != 0 ||
                ((w[38] xor w[40]) and (1 shl 1)) == 0
            ) {
                mask = mask and 0xfffffbff.toInt()
            }
        }
        if (mask and 0x00000800 != 0) mask = mask and (((((w[36] xor w[37]) shl 7)) or 0xfffff7ff.toInt()))
        if (mask and 0x00001000 != 0) mask = mask and (((((w[43] xor w[51]) shl 11)) or 0xffffefff.toInt()))
        if (mask and 0x00002000 != 0) mask = mask and (((((w[37] xor w[38]) shl 9)) or 0xffffdfff.toInt()))
        if (mask and 0x00004000 != 0) {
            if (
                ((w[51] xor (w[52] shl 5)) and (1 shl 6)) != 0 ||
                ((w[49] xor w[51]) and (1 shl 6)) != 0 ||
                ((w[37] xor (w[37] ushr 5)) and (1 shl 1)) != 0 ||
                ((w[35] xor (w[39] ushr 25)) and (1 shl 5)) != 0
            ) {
                mask = mask and 0xffffbfff.toInt()
            }
        }
        if (mask and 0x00008000 != 0) mask = mask and (((((w[38] xor w[39]) shl 11)) or 0xffff7fff.toInt()))
        if (mask and 0x00040000 != 0) mask = mask and (((((w[47] xor w[51]) shl 17)) or 0xfffbffff.toInt()))
        if (mask and 0x00100000 != 0) {
            if (
                ((w[36] xor (w[40] ushr 25)) and (1 shl 3)) != 0 ||
                ((w[35] xor (w[40] shl 2)) and (1 shl 30)) == 0
            ) {
                mask = mask and 0xffefffff.toInt()
            }
        }
        if (mask and 0x00200000 != 0) {
            if (
                ((w[37] xor (w[41] ushr 25)) and (1 shl 3)) != 0 ||
                ((w[36] xor (w[41] shl 2)) and (1 shl 30)) == 0
            ) {
                mask = mask and 0xffdfffff.toInt()
            }
        }
        if (mask and 0x00400000 != 0) {
            if (
                ((w[53] xor (w[54] shl 5)) and (1 shl 6)) != 0 ||
                ((w[51] xor w[53]) and (1 shl 6)) != 0 ||
                ((w[50] xor w[54]) and (1 shl 1)) == 0 ||
                ((w[45] xor (w[46] shl 5)) and (1 shl 6)) != 0 ||
                ((w[37] xor (w[41] ushr 25)) and (1 shl 5)) != 0 ||
                ((w[36] xor (w[41] ushr 30)) and (1 shl 0)) == 0
            ) {
                mask = mask and 0xffbfffff.toInt()
            }
        }
        if (mask and 0x00800000 != 0) {
            if (
                ((w[55] xor w[58]) and (1 shl 29)) == 0 ||
                ((w[38] xor (w[42] ushr 25)) and (1 shl 3)) != 0 ||
                ((w[37] xor (w[42] shl 2)) and (1 shl 30)) == 0
            ) {
                mask = mask and 0xff7fffff.toInt()
            }
        }
        if (mask and 0x01000000 != 0) {
            if (
                ((w[54] xor (w[55] shl 5)) and (1 shl 6)) != 0 ||
                ((w[52] xor w[54]) and (1 shl 6)) != 0 ||
                ((w[51] xor w[55]) and (1 shl 1)) == 0 ||
                ((w[45] xor w[47]) and (1 shl 1)) == 0 ||
                ((w[38] xor (w[42] ushr 25)) and (1 shl 5)) != 0 ||
                ((w[37] xor (w[42] ushr 30)) and (1 shl 0)) == 0
            ) {
                mask = mask and 0xfeffffff.toInt()
            }
        }
        if (mask and 0x02000000 != 0) {
            if (
                ((w[39] xor (w[43] ushr 25)) and (1 shl 3)) != 0 ||
                ((w[38] xor (w[43] shl 2)) and (1 shl 30)) == 0
            ) {
                mask = mask and 0xfdffffff.toInt()
            }
        }
        if (mask and 0x04000000 != 0) {
            if (
                ((w[55] xor (w[56] shl 5)) and (1 shl 6)) != 0 ||
                ((w[53] xor w[55]) and (1 shl 6)) != 0 ||
                ((w[52] xor w[56]) and (1 shl 1)) == 0 ||
                ((w[46] xor w[48]) and (1 shl 1)) == 0 ||
                ((w[39] xor (w[43] ushr 25)) and (1 shl 5)) != 0 ||
                ((w[38] xor (w[43] ushr 30)) and (1 shl 0)) == 0
            ) {
                mask = mask and 0xfbffffff.toInt()
            }
        }
        if (mask and 0x08000000 != 0) {
            if (
                ((w[59] xor w[60]) and (1 shl 29)) != 0 ||
                ((w[40] xor (w[44] ushr 25)) and (1 shl 3)) != 0 ||
                ((w[40] xor (w[44] ushr 25)) and (1 shl 4)) != 0 ||
                ((w[39] xor (w[44] shl 2)) and (1 shl 30)) == 0
            ) {
                mask = mask and 0xf7ffffff.toInt()
            }
        }
        if (mask and 0x10000000 != 0) {
            if (
                ((w[58] xor w[61]) and (1 shl 29)) == 0 ||
                ((w[57] xor (w[61] ushr 25)) and (1 shl 4)) != 0 ||
                ((w[41] xor (w[45] ushr 25)) and (1 shl 3)) != 0 ||
                ((w[41] xor (w[45] ushr 25)) and (1 shl 4)) != 0
            ) {
                mask = mask and 0xefffffff.toInt()
            }
        }
        if (mask and 0x20000000 != 0) {
            if (
                ((w[58] xor (w[62] ushr 25)) and (1 shl 4)) != 0 ||
                ((w[42] xor (w[46] ushr 25)) and (1 shl 3)) != 0 ||
                ((w[42] xor (w[46] ushr 25)) and (1 shl 4)) != 0
            ) {
                mask = mask and 0xdfffffff.toInt()
            }
        }
        if (mask and 0x40000000 != 0) {
            if (
                ((w[59] xor (w[63] ushr 25)) and (1 shl 4)) != 0 ||
                ((w[57] xor (w[59] ushr 25)) and (1 shl 4)) != 0 ||
                ((w[43] xor (w[47] ushr 25)) and (1 shl 3)) != 0 ||
                ((w[43] xor (w[47] ushr 25)) and (1 shl 4)) != 0
            ) {
                mask = mask and 0xbfffffff.toInt()
            }
        }
        if (mask and 0x80000000.toInt() != 0) {
            if (
                ((w[60] xor (w[64] ushr 25)) and (1 shl 4)) != 0 ||
                ((w[44] xor (w[48] ushr 25)) and (1 shl 3)) != 0 ||
                ((w[44] xor (w[48] ushr 25)) and (1 shl 4)) != 0
            ) {
                mask = mask and 0x7fffffff
            }
        }
        return mask
    }

    /** The step vector [index]'s recompression starts from: 58 or 65. */
    fun step(index: Int): Int = steps[index]

    /** The 80 words vector [index]'s two messages differ by, as an exclusive or. */
    fun difference(index: Int): IntArray = differences[index]

    private val steps = intArrayOf(
        58, 58, 58, 58, 58, 58, 58, 58, 58, 58, 58, 65, 65, 65, 65, 65,
        58, 58, 58, 58, 58, 58, 58, 65, 65, 65, 65, 65, 65, 65, 65, 65,
    )

    private val seeds = intArrayOf(
        // I(43, 0)
        0x08000000, 0x9800000c.toInt(), 0xd8000010.toInt(), 0x08000010, 0xb8000010.toInt(), 0x98000000.toInt(), 0x60000000, 0x00000008,
        0xc0000000.toInt(), 0x90000014.toInt(), 0x10000010, 0xb8000014.toInt(), 0x28000000, 0x20000010, 0x48000000, 0x08000018,
        // I(44, 0)
        0xb4000008.toInt(), 0x08000000, 0x9800000c.toInt(), 0xd8000010.toInt(), 0x08000010, 0xb8000010.toInt(), 0x98000000.toInt(), 0x60000000,
        0x00000008, 0xc0000000.toInt(), 0x90000014.toInt(), 0x10000010, 0xb8000014.toInt(), 0x28000000, 0x20000010, 0x48000000,
        // I(45, 0)
        0xf4000014.toInt(), 0xb4000008.toInt(), 0x08000000, 0x9800000c.toInt(), 0xd8000010.toInt(), 0x08000010, 0xb8000010.toInt(), 0x98000000.toInt(),
        0x60000000, 0x00000008, 0xc0000000.toInt(), 0x90000014.toInt(), 0x10000010, 0xb8000014.toInt(), 0x28000000, 0x20000010,
        // I(46, 0)
        0x2c000010, 0xf4000014.toInt(), 0xb4000008.toInt(), 0x08000000, 0x9800000c.toInt(), 0xd8000010.toInt(), 0x08000010, 0xb8000010.toInt(),
        0x98000000.toInt(), 0x60000000, 0x00000008, 0xc0000000.toInt(), 0x90000014.toInt(), 0x10000010, 0xb8000014.toInt(), 0x28000000,
        // I(46, 2)
        0xb0000040.toInt(), 0xd0000053.toInt(), 0xd0000022.toInt(), 0x20000000, 0x60000032, 0x60000043, 0x20000040, 0xe0000042.toInt(),
        0x60000002, 0x80000001.toInt(), 0x00000020, 0x00000003, 0x40000052, 0x40000040, 0xe0000052.toInt(), 0xa0000000.toInt(),
        // I(47, 0)
        0xc8000010.toInt(), 0x2c000010, 0xf4000014.toInt(), 0xb4000008.toInt(), 0x08000000, 0x9800000c.toInt(), 0xd8000010.toInt(), 0x08000010,
        0xb8000010.toInt(), 0x98000000.toInt(), 0x60000000, 0x00000008, 0xc0000000.toInt(), 0x90000014.toInt(), 0x10000010, 0xb8000014.toInt(),
        // I(47, 2)
        0x20000043, 0xb0000040.toInt(), 0xd0000053.toInt(), 0xd0000022.toInt(), 0x20000000, 0x60000032, 0x60000043, 0x20000040,
        0xe0000042.toInt(), 0x60000002, 0x80000001.toInt(), 0x00000020, 0x00000003, 0x40000052, 0x40000040, 0xe0000052.toInt(),
        // I(48, 0)
        0xb800000a.toInt(), 0xc8000010.toInt(), 0x2c000010, 0xf4000014.toInt(), 0xb4000008.toInt(), 0x08000000, 0x9800000c.toInt(), 0xd8000010.toInt(),
        0x08000010, 0xb8000010.toInt(), 0x98000000.toInt(), 0x60000000, 0x00000008, 0xc0000000.toInt(), 0x90000014.toInt(), 0x10000010,
        // I(48, 2)
        0xe000002a.toInt(), 0x20000043, 0xb0000040.toInt(), 0xd0000053.toInt(), 0xd0000022.toInt(), 0x20000000, 0x60000032, 0x60000043,
        0x20000040, 0xe0000042.toInt(), 0x60000002, 0x80000001.toInt(), 0x00000020, 0x00000003, 0x40000052, 0x40000040,
        // I(49, 0)
        0x18000000, 0xb800000a.toInt(), 0xc8000010.toInt(), 0x2c000010, 0xf4000014.toInt(), 0xb4000008.toInt(), 0x08000000, 0x9800000c.toInt(),
        0xd8000010.toInt(), 0x08000010, 0xb8000010.toInt(), 0x98000000.toInt(), 0x60000000, 0x00000008, 0xc0000000.toInt(), 0x90000014.toInt(),
        // I(49, 2)
        0x60000000, 0xe000002a.toInt(), 0x20000043, 0xb0000040.toInt(), 0xd0000053.toInt(), 0xd0000022.toInt(), 0x20000000, 0x60000032,
        0x60000043, 0x20000040, 0xe0000042.toInt(), 0x60000002, 0x80000001.toInt(), 0x00000020, 0x00000003, 0x40000052,
        // I(50, 0)
        0x0800000c, 0x18000000, 0xb800000a.toInt(), 0xc8000010.toInt(), 0x2c000010, 0xf4000014.toInt(), 0xb4000008.toInt(), 0x08000000,
        0x9800000c.toInt(), 0xd8000010.toInt(), 0x08000010, 0xb8000010.toInt(), 0x98000000.toInt(), 0x60000000, 0x00000008, 0xc0000000.toInt(),
        // I(50, 2)
        0x20000030, 0x60000000, 0xe000002a.toInt(), 0x20000043, 0xb0000040.toInt(), 0xd0000053.toInt(), 0xd0000022.toInt(), 0x20000000,
        0x60000032, 0x60000043, 0x20000040, 0xe0000042.toInt(), 0x60000002, 0x80000001.toInt(), 0x00000020, 0x00000003,
        // I(51, 0)
        0xe8000000.toInt(), 0x0800000c, 0x18000000, 0xb800000a.toInt(), 0xc8000010.toInt(), 0x2c000010, 0xf4000014.toInt(), 0xb4000008.toInt(),
        0x08000000, 0x9800000c.toInt(), 0xd8000010.toInt(), 0x08000010, 0xb8000010.toInt(), 0x98000000.toInt(), 0x60000000, 0x00000008,
        // I(51, 2)
        0xa0000003.toInt(), 0x20000030, 0x60000000, 0xe000002a.toInt(), 0x20000043, 0xb0000040.toInt(), 0xd0000053.toInt(), 0xd0000022.toInt(),
        0x20000000, 0x60000032, 0x60000043, 0x20000040, 0xe0000042.toInt(), 0x60000002, 0x80000001.toInt(), 0x00000020,
        // I(52, 0)
        0x04000010, 0xe8000000.toInt(), 0x0800000c, 0x18000000, 0xb800000a.toInt(), 0xc8000010.toInt(), 0x2c000010, 0xf4000014.toInt(),
        0xb4000008.toInt(), 0x08000000, 0x9800000c.toInt(), 0xd8000010.toInt(), 0x08000010, 0xb8000010.toInt(), 0x98000000.toInt(), 0x60000000,
        // II(45, 0)
        0xec000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x2c000004, 0xbc000018.toInt(), 0xb0000010.toInt(), 0x0000000c,
        0xb8000010.toInt(), 0x08000018, 0x78000010, 0x08000014, 0x70000010, 0xb800001c.toInt(), 0xe8000000.toInt(), 0xb0000004.toInt(),
        // II(46, 0)
        0x2400001c, 0xec000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x2c000004, 0xbc000018.toInt(), 0xb0000010.toInt(),
        0x0000000c, 0xb8000010.toInt(), 0x08000018, 0x78000010, 0x08000014, 0x70000010, 0xb800001c.toInt(), 0xe8000000.toInt(),
        // II(46, 2)
        0x90000070.toInt(), 0xb0000053.toInt(), 0x30000008, 0x00000043, 0xd0000072.toInt(), 0xb0000010.toInt(), 0xf0000062.toInt(), 0xc0000042.toInt(),
        0x00000030, 0xe0000042.toInt(), 0x20000060, 0xe0000041.toInt(), 0x20000050, 0xc0000041.toInt(), 0xe0000072.toInt(), 0xa0000003.toInt(),
        // II(47, 0)
        0x20000010, 0x2400001c, 0xec000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x2c000004, 0xbc000018.toInt(),
        0xb0000010.toInt(), 0x0000000c, 0xb8000010.toInt(), 0x08000018, 0x78000010, 0x08000014, 0x70000010, 0xb800001c.toInt(),
        // II(48, 0)
        0xbc00001a.toInt(), 0x20000010, 0x2400001c, 0xec000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x2c000004,
        0xbc000018.toInt(), 0xb0000010.toInt(), 0x0000000c, 0xb8000010.toInt(), 0x08000018, 0x78000010, 0x08000014, 0x70000010,
        // II(49, 0)
        0x3c000004, 0xbc00001a.toInt(), 0x20000010, 0x2400001c, 0xec000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(),
        0x2c000004, 0xbc000018.toInt(), 0xb0000010.toInt(), 0x0000000c, 0xb8000010.toInt(), 0x08000018, 0x78000010, 0x08000014,
        // II(49, 2)
        0xf0000010.toInt(), 0xf000006a.toInt(), 0x80000040.toInt(), 0x90000070.toInt(), 0xb0000053.toInt(), 0x30000008, 0x00000043, 0xd0000072.toInt(),
        0xb0000010.toInt(), 0xf0000062.toInt(), 0xc0000042.toInt(), 0x00000030, 0xe0000042.toInt(), 0x20000060, 0xe0000041.toInt(), 0x20000050,
        // II(50, 0)
        0xb400001c.toInt(), 0x3c000004, 0xbc00001a.toInt(), 0x20000010, 0x2400001c, 0xec000014.toInt(), 0x0c000002, 0xc0000010.toInt(),
        0xb400001c.toInt(), 0x2c000004, 0xbc000018.toInt(), 0xb0000010.toInt(), 0x0000000c, 0xb8000010.toInt(), 0x08000018, 0x78000010,
        // II(50, 2)
        0xd0000072.toInt(), 0xf0000010.toInt(), 0xf000006a.toInt(), 0x80000040.toInt(), 0x90000070.toInt(), 0xb0000053.toInt(), 0x30000008, 0x00000043,
        0xd0000072.toInt(), 0xb0000010.toInt(), 0xf0000062.toInt(), 0xc0000042.toInt(), 0x00000030, 0xe0000042.toInt(), 0x20000060, 0xe0000041.toInt(),
        // II(51, 0)
        0xc0000010.toInt(), 0xb400001c.toInt(), 0x3c000004, 0xbc00001a.toInt(), 0x20000010, 0x2400001c, 0xec000014.toInt(), 0x0c000002,
        0xc0000010.toInt(), 0xb400001c.toInt(), 0x2c000004, 0xbc000018.toInt(), 0xb0000010.toInt(), 0x0000000c, 0xb8000010.toInt(), 0x08000018,
        // II(51, 2)
        0x00000043, 0xd0000072.toInt(), 0xf0000010.toInt(), 0xf000006a.toInt(), 0x80000040.toInt(), 0x90000070.toInt(), 0xb0000053.toInt(), 0x30000008,
        0x00000043, 0xd0000072.toInt(), 0xb0000010.toInt(), 0xf0000062.toInt(), 0xc0000042.toInt(), 0x00000030, 0xe0000042.toInt(), 0x20000060,
        // II(52, 0)
        0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x3c000004, 0xbc00001a.toInt(), 0x20000010, 0x2400001c, 0xec000014.toInt(),
        0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x2c000004, 0xbc000018.toInt(), 0xb0000010.toInt(), 0x0000000c, 0xb8000010.toInt(),
        // II(53, 0)
        0xcc000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x3c000004, 0xbc00001a.toInt(), 0x20000010, 0x2400001c,
        0xec000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x2c000004, 0xbc000018.toInt(), 0xb0000010.toInt(), 0x0000000c,
        // II(54, 0)
        0x0400001c, 0xcc000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x3c000004, 0xbc00001a.toInt(), 0x20000010,
        0x2400001c, 0xec000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x2c000004, 0xbc000018.toInt(), 0xb0000010.toInt(),
        // II(55, 0)
        0x00000010, 0x0400001c, 0xcc000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x3c000004, 0xbc00001a.toInt(),
        0x20000010, 0x2400001c, 0xec000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x2c000004, 0xbc000018.toInt(),
        // II(56, 0)
        0x2600001a, 0x00000010, 0x0400001c, 0xcc000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x3c000004,
        0xbc00001a.toInt(), 0x20000010, 0x2400001c, 0xec000014.toInt(), 0x0c000002, 0xc0000010.toInt(), 0xb400001c.toInt(), 0x2c000004,
    )

    private val differences: Array<IntArray> = Array(32) { index ->
        IntArray(80).also { words ->
            seeds.copyInto(words, 0, index * 16, index * 16 + 16)
            for (t in 16 until 80) words[t] = (words[t - 3] xor words[t - 8] xor words[t - 14] xor words[t - 16]).rotateLeft(1)
        }
    }
}
