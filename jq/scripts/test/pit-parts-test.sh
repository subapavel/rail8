#!/usr/bin/env bash
# Script test for scripts/pit-parts.java: the classes of each part, the merge of the parts' reports and the weights
# read from a PIT log. Throwaway engine root per case, set through PIT_PARTS_ROOT.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
tool=$here/../pit-parts.java
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fails=0
check() { if [ "$2" != "$3" ]; then echo "FAIL $1: expected '$3' got '$2'"; fails=1; else echo "ok   $1"; fi; }
run() { PIT_PARTS_ROOT=$root java "$tool" "$@" > "$tmp/out" 2> "$tmp/err"; echo $?; }

n=0
fresh() { n=$((n + 1)); root=$tmp/r$n; mkdir -p "$root/quality"; }
classfile() { mkdir -p "$root/$1/target/classes/$(dirname "$2")"; touch "$root/$1/target/classes/$2.class"; }

# --- classes: the slowest class first, each into the part with the fewest seconds ---
fresh
for c in a/Big a/Mid a/Small a/Tiny 'a/Big$Inner' a/module-info a/package-info; do classfile m "$c"; done
printf 'm\ta.Big\t100\nm\ta.Mid\t60\nm\ta.Small\t50\nm\ta.Tiny\t5\nother\ta.Tiny\t999\n' > "$root/quality/pit-weights.tsv"
check "part 1 of 2 runs" "$(run classes m 2 1 m)" 0
check "part 1 of 2 holds the slowest class alone with the smallest" "$(cat "$tmp/out")" 'a.Big,a.Big$*,a.Tiny,a.Tiny$*'
run classes m 2 2 m > /dev/null
check "part 2 of 2 holds the next two" "$(cat "$tmp/out")" 'a.Mid,a.Mid$*,a.Small,a.Small$*'
run classes m 1 1 m > /dev/null
check "one part holds every top-level class, no module-info or package-info" "$(cat "$tmp/out")" \
  'a.Big,a.Big$*,a.Mid,a.Mid$*,a.Small,a.Small$*,a.Tiny,a.Tiny$*'
all=$( (for p in 1 2 3; do run classes m 3 "$p" m > /dev/null; tr ',' '\n' < "$tmp/out"; done) | grep -v '\$' | sort | tr '\n' ' ')
check "three parts hold each class once" "$all" 'a.Big a.Mid a.Small a.Tiny '
run classes m 3 2 m > /dev/null
first=$(cat "$tmp/out")
run classes m 3 2 m > /dev/null
check "the same part twice is the same list" "$(cat "$tmp/out")" "$first"

# --- classes: a class without a measured line counts as 1 second, so such classes spread over the parts ---
fresh
for c in p/A p/B p/New1 p/New2 p/New3 p/New4; do classfile m "$c"; done
printf 'run\tclass\tseconds\nm\tp.A\t10\nm\tp.B\t10\n' > "$root/quality/pit-weights.tsv"
run classes m 2 1 m > /dev/null
check "part 1 of 2 takes every other new class" "$(cat "$tmp/out")" 'p.A,p.A$*,p.New1,p.New1$*,p.New3,p.New3$*'
run classes m 2 2 m > /dev/null
check "part 2 of 2 takes the others" "$(cat "$tmp/out")" 'p.B,p.B$*,p.New2,p.New2$*,p.New4,p.New4$*'

# --- classes: several modules, and the errors ---
fresh
classfile m1 x/One
classfile m2 y/Two
run classes r 1 1 m1 m2 > /dev/null
check "classes of two modules" "$(cat "$tmp/out")" 'x.One,x.One$*,y.Two,y.Two$*'
check "a module not compiled fails" "$(run classes r 1 1 m1 m3)" 1
check "part 0 is a usage error" "$(run classes r 2 0 m1)" 2
check "part above parts is a usage error" "$(run classes r 2 3 m1)" 2

# --- merge ---
fresh
mutation() { printf "<mutation detected='%s' status='%s' numberOfTestsRun='1'><sourceFile>A.java</sourceFile><mutatedClass>%s</mutatedClass><mutatedMethod>m</mutatedMethod><methodDescription>()V</methodDescription><lineNumber>%s</lineNumber><mutator>M</mutator><indexes><index>%s</index></indexes><killingTest/><description>d</description></mutation>\n" "$@"; }
report() { f=$1; shift; { printf '<?xml version="1.0" encoding="UTF-8"?>\n<mutations partial="true">\n'; "$@"; printf '</mutations>\n'; } > "$f"; }
report "$tmp/p1.xml" mutation true KILLED a.A 1 0
report "$tmp/p2.xml" eval 'mutation false SURVIVED a.B 2 0; mutation true TIMED_OUT a.B 3 1'
check "merge of two parts" "$(run merge "$root/m/target/pit-reports/mutations.xml" "$tmp/p1.xml" "$tmp/p2.xml")" 0
check "merged report holds the three mutations" "$(grep -c '<mutation ' "$root/m/target/pit-reports/mutations.xml")" 3
check "merged report keeps PIT's root element" "$(sed -n 2p "$root/m/target/pit-reports/mutations.xml")" '<mutations partial="true">'
check "merged report is well-formed XML" \
  "$(java --source 25 /dev/stdin "$root/m/target/pit-reports/mutations.xml" <<'JAVA' 2> /dev/null
class W { public static void main(String[] a) throws Exception {
  javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new java.io.File(a[0]));
  System.out.print("ok"); } }
JAVA
)" ok
report "$tmp/p3.xml" mutation true KILLED a.A 1 0
check "a mutant in two parts fails" "$(run merge "$tmp/x.xml" "$tmp/p1.xml" "$tmp/p3.xml")" 1
check "a missing part fails" "$(run merge "$tmp/x.xml" "$tmp/p1.xml" "$tmp/none.xml")" 1
printf 'nothing\n' > "$tmp/bad.xml"
check "a file that is no PIT report fails" "$(run merge "$tmp/x.xml" "$tmp/bad.xml")" 1
report "$tmp/p4.xml" mutation true KILLED a.A 1 1
check "the same line with another index is another mutant" "$(run merge "$tmp/x.xml" "$tmp/p1.xml" "$tmp/p4.xml")" 0

# --- weights: from the first mutant to the last verdict, plus one minion start ---
fresh
line() { printf '%s stderr  : %s PIT >> FINE : %s\n' "$1" "$1" "$2"; }
id() { printf 'MutationIdentifier [location=Location [clazz=%s, method=m, methodDesc=()V], indexes=[%s], mutator=M]' "$1" "$2"; }
{
  line '1:00:00 PM' "Running mutation MutationDetails [id=$(id a.Slow 1), filename=A.java]"
  line '1:00:00 PM' "Running mutation MutationDetails [id=$(id a.Fast 1), filename=B.java]"
  line '1:00:02 PM' "Mutation $(id a.Fast 1) detected = KILLED"
  line '1:00:02 PM' 'processed mutation in 2000 ms.'
  line '1:00:10 PM' "Mutation $(id a.Slow 1) detected = SURVIVED"
  line '1:00:10 PM' 'processed mutation in 10000 ms.'
  line '1:00:10 PM' "Running mutation MutationDetails [id=$(id a.Slow 2), filename=A.java]"
  line '1:00:10 PM' "Running mutation MutationDetails [id=$(id 'a.Fast$Inner' 1), filename=B.java]"
  printf '1:00:14 PM PIT >> WARNING : Minion exited abnormally due to TIMED_OUT\n'
  line '1:00:15 PM' "Mutation $(id 'a.Fast$Inner' 1) detected = KILLED"
  line '1:00:15 PM' 'processed mutation in 5000 ms.'
  line '1:00:20 PM' "Running mutation MutationDetails [id=$(id a.Slow 3), filename=A.java]"
  line '1:00:21 PM' "Mutation $(id a.Slow 3) detected = KILLED"
  line '1:00:21 PM' 'processed mutation in 1000 ms.'
} > "$tmp/pit.log"
check "weights run" "$(run weights m "$tmp/pit.log")" 0
# a.Slow: 21 s from its first start to its last verdict, plus the one restart, 6 s, as its first minion's start.
# a.Fast: 2 s, plus its slowest mutant, 2 s; a.Fast$Inner: 5 s, plus 5 s; both under a.Fast.
check "weights of the log" "$(cat "$tmp/out")" "$(printf 'm\ta.Fast\t14\nm\ta.Slow\t27')"

exit $fails
