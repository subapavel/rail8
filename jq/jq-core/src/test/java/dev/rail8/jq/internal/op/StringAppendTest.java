package dev.rail8.jq.internal.op;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import dev.rail8.jq.internal.value.BuiltString;
import dev.rail8.jq.query.run.Charges;
import dev.rail8.jq.query.run.Owner;
import dev.rail8.jq.query.run.RunState;
import dev.rail8.jq.query.run.Termination;
import org.junit.jupiter.api.Test;

/**
 * Appends under an owner ({@link Strings#append}): a string whose buffer carries the owner and is filled to the
 * string's end grows in place; any other string, one of another owner, one with no owner and one that no longer ends
 * at the fill, is copied once into a buffer that carries the owner. A string, once made, never changes; growth charges
 * only the room it adds, at most twice the final length in all; an append the budget refuses changes nothing.
 */
class StringAppendTest {
  private static RunState running(long bytesBuilt) {
    RunState state = new RunState();
    state.begin(Long.MAX_VALUE, Long.MAX_VALUE, bytesBuilt, Long.MAX_VALUE);
    return state;
  }

  @Test
  void aStringEndingAtTheFillGrowsInPlaceAndTheOldOneKeepsItsBytes() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltString first = Strings.append(state, o, BuiltString.of("ab"), BuiltString.of("c"));
    BuiltString grown = Strings.append(state, o, first, BuiltString.of("d"));
    BuiltString again = Strings.append(state, o, grown, BuiltString.of("e"));

    assertThat(first.value()).as("the first append").isEqualTo("abc");
    assertThat(grown.value()).as("the second").isEqualTo("abcd");
    assertThat(again.value()).as("the third").isEqualTo("abcde");
    assertThat(again.bytes()).as("the third append writes in the second's array: it had the room").isSameAs(grown.bytes());
    assertThat(grown.capacity()).as("the second append doubled the first's room").isEqualTo(6);
  }

  @Test
  void aStringThatNoLongerEndsAtTheFillIsCopied() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltString s = Strings.append(state, o, Strings.append(state, o, BuiltString.of("x"), BuiltString.of("y")), BuiltString.of("z"));
    BuiltString a = Strings.append(state, o, s, BuiltString.of("a"));
    BuiltString b = Strings.append(state, o, s, BuiltString.of("b"));

    assertThat(a.bytes()).as("the first append from s writes in s's array: it has the room").isSameAs(s.bytes());
    assertThat(b.bytes()).as("the second append from s copies: s no longer ends at the fill").isNotSameAs(s.bytes());
    assertThat(s.grows(o)).as("s grows").isFalse();
    assertThat(s.value()).as("s itself").isEqualTo("xyz");
    assertThat(a.value()).as("the first append from s, after the second").isEqualTo("xyza");
    assertThat(b.value()).as("the second append from s").isEqualTo("xyzb");
    assertThat(b.grows(o)).as("the copy carries the owner and ends at its fill").isTrue();
  }

  @Test
  void aStringOfAnotherOwnerOrNoneIsCopied() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltString theirs = Strings.append(state, new Owner(), BuiltString.of("ab"), BuiltString.of("c"));
    BuiltString plain = BuiltString.of(new byte[] {'p', 'q'});

    assertThat(Strings.append(state, o, theirs, BuiltString.of("d")).bytes()).as("another owner's string, copied").isNotSameAs(theirs.bytes());
    assertThat(theirs.grows(o)).as("another owner's string grows under o").isFalse();
    assertThat(Strings.append(state, o, plain, BuiltString.of("r")).bytes()).as("a string of no owner, copied").isNotSameAs(plain.bytes());
    assertThat(plain.value()).as("the string of no owner").isEqualTo("pq");
  }

  @Test
  void growthChargesOnlyTheRoomItAdds() {
    RunState state = running(Long.MAX_VALUE);
    Owner o = new Owner();
    BuiltString s = Strings.append(state, o, BuiltString.of(""), BuiltString.of("a"));
    long first = state.built();
    for (int i = 1; i < 1000; i++) {
      s = Strings.append(state, o, s, BuiltString.of("a"));
    }

    assertThat(first).as("the first copy, charged as a string").isEqualTo(Charges.STRING + 1);
    assertThat(s.byteLength()).as("the length").isEqualTo(1000);
    assertThat(state.built() - first).as("the growth's charges: the room added, under twice the final length").isEqualTo(s.capacity() - 1L).isLessThan(2 * 1000);
  }

  @Test
  void anAppendTheBudgetRefusesChangesNothing() {
    Owner o = new Owner();
    RunState state = running(Charges.STRING + 4 + 4);
    BuiltString s = Strings.append(state, o, BuiltString.of("ab"), BuiltString.of("cd"));
    BuiltString t = Strings.append(state, o, s, BuiltString.of("efgh"));

    assertThatExceptionOfType(Termination.class).isThrownBy(() -> Strings.append(state, o, t, BuiltString.of("i")));
    assertThat(t.value()).as("the string the refused append started from").isEqualTo("abcdefgh");
    assertThat(t.grows(o)).as("its buffer's fill, unchanged").isTrue();
    assertThat(Strings.append(running(Long.MAX_VALUE), o, t, BuiltString.of("j")).value()).as("an append after the refused one").isEqualTo("abcdefghj");
  }
}
