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
    void same_reads_no_byte_at_or_after_the_end_of_either_range() {
        Random r = new Random(5);
        for (int len = 1; len < 8; len++) {
            for (int ao = 0; ao <= 9; ao++) {
                // each array ends where its range ends: a read past the range would throw
                byte[] a = new byte[ao + len];
                byte[] b = new byte[8 + len];
                r.nextBytes(a);
                r.nextBytes(b);
                System.arraycopy(a, ao, b, 8, len);
                assertThat(Hashing.backward(ao, 8, len)).isEqualTo(ao + len >= 8);
                assertThat(Hashing.same(a, ao, b, 8, len)).as("len %d at %d", len, ao).isTrue();
                b[8 + len - 1] ^= 1;
                assertThat(Hashing.same(a, ao, b, 8, len)).as("last byte, len %d at %d", len, ao).isFalse();
                b[8 + len - 1] ^= 1;
                b[8] ^= 1;
                assertThat(Hashing.same(a, ao, b, 8, len)).as("first byte, len %d at %d", len, ao).isFalse();
                b[8] ^= 1;
                // the bytes before a range are read and shifted off
                b[7] ^= 1;
                assertThat(Hashing.same(a, ao, b, 8, len)).as("byte before, len %d at %d", len, ao).isTrue();
            }
        }
        assertThat(Hashing.backward(8, 8, 0)).isFalse();
        assertThat(Hashing.backward(8, 8, 8)).isFalse();
    }
}
