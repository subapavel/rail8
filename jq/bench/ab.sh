#!/usr/bin/env bash
# Compares two benchmark jars on one JMH row, fork by fork: the measurement behind a speed gate "B not slower than A",
# and the A/A check of that measurement (B a byte-identical copy of A).
#
#   bench/ab.sh <jar-a> <jar-b> <rounds> <pairs> <jmh-args>...
#
#   <jar-a>       the baseline's benchmark jar (bench/jmh/target/benchmarks.jar of its build)
#   <jar-b>       the change's benchmark jar
#   <rounds>      how many runs, one ratio each; a gate reads three
#   <pairs>       pairs of one-fork runs per round, an even number, so that each jar goes first equally often
#   <jmh-args>    the benchmark and one row (-p for every parameter), with warm-up and measurement, as JMH's command line
#                 takes them; the script adds -f 1 -foe true, so they must not set -f
#
# The machine's speed drifts by tens of percent over minutes, while two forks a few seconds apart see nearly the same
# machine. A jar's forks therefore never run as a block: a pair is one fork of each jar back to back, A first in odd
# pairs and B first in even ones. A fork's time is the median of its measured iterations, a pair's ratio is B's time
# over A's, and a round's ratio is the median of its pairs' ratios.
#
# Output: a header of `# key: value` lines, then one line per round,
#   round <r>  b/a <ratio>  a <median of A's fork times>  b <median of B's fork times>
# Each fork's JMH output is kept in the directory AB_LOGS (default: a new temporary directory), named
# <round>-<pair>-<a|b>.log. Environment: JAVA (default java), AB_LOGS.
# Exit codes: 0 ok, 1 a fork failed (an iteration that fails fails it), measured nothing or ran more than one row,
# 2 usage.
set -uo pipefail

usage() { echo "usage: $0 <jar-a> <jar-b> <rounds> <pairs> <jmh-args>..." >&2; exit 2; }
[ $# -ge 5 ] || usage
jar_a=$1 jar_b=$2 rounds=$3 pairs=$4
shift 4
[[ $rounds =~ ^[1-9][0-9]*$ && $pairs =~ ^[1-9][0-9]*$ ]] || usage
((pairs % 2 == 0)) || { echo "ab.sh: <pairs> must be even, so that each jar goes first equally often" >&2; exit 2; }
for arg in "$@"; do
  [[ ! $arg =~ ^-f[0-9]*$ ]] || { echo "ab.sh: -f is set here, one fork per run" >&2; exit 2; }
done
java=${JAVA:-java}
logs=${AB_LOGS:-$(mktemp -d)}
mkdir -p "$logs"

# median: the median of the numbers on standard input, one per line; nothing when there are none.
median() {
  sort -g | awk '{ v[NR] = $1 } END { if (NR) printf "%.6f\n", NR % 2 ? v[(NR + 1) / 2] : (v[NR / 2] + v[NR / 2 + 1]) / 2 }'
}

# fork <a|b> <jar> <log>: one fork of the row; prints the median of its measured iterations.
fork() {
  if ! "$java" -jar "$2" "${@:4}" -f 1 -foe true > "$3" 2>&1; then
    echo "ab.sh: the fork of $1 failed, see $3" >&2
    return 1
  fi
  local rows
  rows=$(grep -c '^# Benchmark:' "$3")
  if [ "$rows" -ne 1 ]; then
    echo "ab.sh: the fork of $1 ran $rows rows, not one, see $3" >&2
    return 1
  fi
  local median
  median=$(awk '/^Iteration +[0-9]+:/ { print $3 }' "$3" | median)
  if [ -z "$median" ]; then
    echo "ab.sh: the fork of $1 measured no iteration, see $3" >&2
    return 1
  fi
  echo "$median"
}

echo "# a: $jar_a"
echo "# b: $jar_b"
echo "# jmh: $* -f 1 -foe true"
echo "# rounds: $rounds, pairs per round: $pairs"
echo "# logs: $logs"
for ((r = 1; r <= rounds; r++)); do
  a_times=() b_times=() ratios=()
  for ((p = 1; p <= pairs; p++)); do
    if ((p % 2)); then order="a b"; else order="b a"; fi
    for side in $order; do
      if [ "$side" = a ]; then jar=$jar_a; else jar=$jar_b; fi
      t=$(fork "$side" "$jar" "$logs/$r-$p-$side.log" "$@") || exit 1
      if [ "$side" = a ]; then ta=$t; else tb=$t; fi
    done
    a_times+=("$ta") b_times+=("$tb")
    ratios+=("$(awk -v a="$ta" -v b="$tb" 'BEGIN { printf "%.6f\n", b / a }')")
  done
  printf 'round %d  b/a %.3f  a %.2f  b %.2f\n' "$r" \
    "$(printf '%s\n' "${ratios[@]}" | median)" \
    "$(printf '%s\n' "${a_times[@]}" | median)" \
    "$(printf '%s\n' "${b_times[@]}" | median)"
done
