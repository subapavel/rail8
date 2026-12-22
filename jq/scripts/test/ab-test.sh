#!/usr/bin/env bash
# Script test for bench/ab.sh, with a fake java that prints JMH's iteration lines from a list of fork times per jar.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
ab=$here/../../bench/ab.sh
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fails=0
check() { if [ "$2" != "$3" ]; then echo "FAIL $1: expected '$3' got '$2'"; fails=1; else echo "ok   $1"; fi; }

# The fake java: `java -jar <jar> <args>` appends "<jar> <args>" to calls, takes the next line of <jar>.times as the
# fork's time t and prints the lines of one JMH fork, with the measured iterations t - 1, t and t + 5 (median t).
# FAKE_ROWS=2 prints a second row; FAKE_RC exits with that code after printing.
cat > "$tmp/java" <<'SH'
#!/usr/bin/env bash
jar=$2
shift 2
echo "$(basename "$jar") $*" >> "$FAKE_DIR/calls"
n=$(grep -c "^$(basename "$jar") " "$FAKE_DIR/calls")
t=$(sed -n "${n}p" "$jar.times")
for r in $(seq "${FAKE_ROWS:-1}"); do
  echo "# Benchmark: dev.rail8.jq.bench.Diagnostics.operation"
  echo "# Warmup Iteration   1: 999.000 us/op"
  [ -z "$t" ] || printf 'Iteration   1: %s us/op\nIteration   2: %s us/op\nIteration   3: %s us/op\n' \
    "$(awk -v t="$t" 'BEGIN { print t - 1 }')" "$t" "$(awk -v t="$t" 'BEGIN { print t + 5 }')"
done
exit "${FAKE_RC:-0}"
SH
chmod +x "$tmp/java"
export FAKE_DIR=$tmp JAVA=$tmp/java
fork_times() { printf '%s\n' "${@:2}" > "$tmp/$1.jar.times"; }
run() { rm -f "$tmp/calls"; "$ab" "$tmp/a.jar" "$tmp/b.jar" "$@" > "$tmp/out" 2> "$tmp/err"; echo $?; }

fork_times a 10 20 40 10
fork_times b 11 18 44 11
check "a round runs" "$(run 1 4 Diagnostics -p cell=x -wi 1 -i 3)" 0
check "the pairs alternate which jar goes first" "$(cut -d' ' -f1 "$tmp/calls" | tr '\n' ' ')" "a.jar b.jar b.jar a.jar a.jar b.jar b.jar a.jar "
check "each run is one fork of the caller's row, failing on a failed iteration" "$(sed -n 1p "$tmp/calls")" \
  "a.jar Diagnostics -p cell=x -wi 1 -i 3 -f 1 -foe true"
# Pairs 1.1, 0.9, 1.1 and 1.1: their median is 1.1, while the median of B's forks over A's would be 14.5 / 15.
check "a round's ratio is the median of its pairs' ratios" "$(grep '^round' "$tmp/out")" "round 1  b/a 1.100  a 15.00  b 14.50"

fork_times a 10 10 10 10
fork_times b 10 12 10 12
check "two rounds run" "$(run 2 2 Diagnostics)" 0
check "two rounds print one line each" "$(grep '^round' "$tmp/out" | tr '\n' '|')" \
  "round 1  b/a 1.100  a 10.00  b 11.00|round 2  b/a 1.100  a 10.00  b 11.00|"

check "a run of two rows fails" "$(FAKE_ROWS=2 run 1 2 Diagnostics)" 1
check "a failed fork fails" "$(FAKE_RC=1 run 1 2 Diagnostics)" 1
fork_times a
check "a fork without measured iterations fails" "$(run 1 2 Diagnostics)" 1
fork_times a 10 10
check "the caller's -f is refused" "$(run 1 2 Diagnostics -f 5)" 2
check "the caller's -f joined to its count is refused" "$(run 1 2 Diagnostics -f5)" 2
check "an odd pair count is refused" "$(run 1 3 Diagnostics)" 2
check "too few arguments are refused" "$(run 1 2)" 2
check "a round count that is no number is refused" "$(run x 2 Diagnostics)" 2

exit "$fails"
