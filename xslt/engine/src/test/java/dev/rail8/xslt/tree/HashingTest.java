package dev.rail8.xslt.tree;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The byte compare of the names tables against a plain one, at every length and place, near the ends of the arrays too. */
class HashingTest {

    @Test
    void same_agrees_with_a_plain_compare_at_every_length_offset_and_differing_byte() {
        Random r = new Random(11);
        for (int size = 1; size <= 40; size++) {
            byte[] a = new byte[size];
            byte[] b = new byte[size + 5];
            r.nextBytes(a);
            r.nextBytes(b);
            for (int len = 0; len <= size; len++) {
                for (int ao = 0; ao + len <= size; ao++) {
                    int bo = (ao * 7 + len) % (b.length - len + 1);
                    System.arraycopy(a, ao, b, bo, len);
                    assertThat(Hashing.same(a, ao, b, bo, len)).as("equal, len %d at %d and %d", len, ao, bo).isTrue();
                    for (int i = 0; i < len; i++) {
                        b[bo + i] ^= (byte) (1 << (i % 8));
                        assertThat(Hashing.same(a, ao, b, bo, len)).as("byte %d of %d differs", i, len).isFalse();
                        b[bo + i] ^= (byte) (1 << (i % 8));
                    }
                    if (bo + len < b.length) {
                        b[bo + len] ^= 1;
                        assertThat(Hashing.same(a, ao, b, bo, len)).as("the byte after %d is not compared", len).isTrue();
                        b[bo + len] ^= 1;
                    }
                    assertThat(Hashing.same(a, ao, b, bo, len))
                            .isEqualTo(Arrays.equals(a, ao, ao + len, b, bo, bo + len));
                }
            }
        }
    }

    @Test
    void same_reads_no_byte_past_either_end_it_is_given() {
        byte[] a = {'a', 'b', 'c', 9, 9, 9, 9, 9, 9, 9, 9, 9};
        byte[] b = {'a', 'b', 'c', 7, 7, 7, 7, 7, 7, 7, 7, 7};
        // eight bytes readable before both ends: one masked read of each
        assertThat(Hashing.wide(0, 8, 0, 8, 3)).isTrue();
        assertThat(Hashing.same(a, 0, 8, b, 0, 8, 3)).isTrue();
        // fewer before either end: the bytes past it are never read, though the array goes on
        assertThat(Hashing.wide(0, 3, 0, 12, 3)).isFalse();
        assertThat(Hashing.wide(0, 12, 0, 3, 3)).isFalse();
        assertThat(Hashing.wide(4, 11, 0, 12, 3)).isFalse();
        assertThat(Hashing.same(a, 0, 3, b, 0, 3, 3)).isTrue();
        assertThat(Hashing.same(a, 0, b, 0, 3)).isTrue();
        assertThat(Hashing.same(a, 0, 3, b, 1, 4, 3)).isFalse();
    }
}
