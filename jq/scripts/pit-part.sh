#!/usr/bin/env bash
# One part of the nightly PIT run (jq-nightly.yml, jobs mutation-part and mutation-oracle), the same way locally:
#
#   scripts/pit-part.sh <run> <parts> <part>      from the engine's root, jq/
#
# <run> is the module whose PIT run it makes: query-core or jq-core (their own runs), jq-cli or oracle (the crossModule
# runs: jq-cli's mutates query-core, jq-core and jq-cli, oracle's only jq-core). The modules it depends on are built but
# their own runs are left out. The part mutates the classes scripts/pit-parts.java gives it; oracle's run needs
# jq-core's own report in place first. PIT logs with -Dverbose=true into <run>/target/pit-part.log; the summary goes to
# the console. It writes <run>/target/pit-reports/ (mutations.xml). The part's seconds per class, the lines
# quality/pit-weights.tsv takes: java scripts/pit-parts.java weights <run> <run>/target/pit-part.log
# Exit codes: Maven's, 2 usage.
set -uo pipefail
[ $# -eq 3 ] || { echo "usage: $0 <run> <parts> <part>" >&2; exit 2; }
run=$1 parts=$2 part=$3
case $run in
  query-core) modules=(query-core); skip=() ;;
  jq-core) modules=(jq-core); skip=(-Dpit.skip.query-core=true) ;;
  jq-cli) modules=(query-core jq-core jq-cli); skip=(-Dpit.skip.query-core=true -Dpit.skip.jq-core=true) ;;
  oracle) modules=(jq-core); skip=(-Dpit.skip.query-core=true -Dpit.skip.jq-core=true -Dpit.skip.jq-cli=true) ;;
  *) echo "usage: $0 <run> <parts> <part>; <run> is query-core, jq-core, jq-cli or oracle" >&2; exit 2 ;;
esac
cd "$(dirname "$0")/.." || exit 2

../mvnw -B -q -pl "$run" -am test-compile || exit $?
classes=$(java scripts/pit-parts.java classes "$run" "$parts" "$part" "${modules[@]}") || exit $?
log=$run/target/pit-part.log
start=$(date +%s)
../mvnw -B -pl "$run" -am test-compile org.pitest:pitest-maven:mutationCoverage -Dverbose=true \
  "-Dpit.targetClasses=$classes" "${skip[@]}" > "$log" 2>&1
rc=$?
grep -a -E 'PIT >> (INFO|WARNING|SEVERE) : |>> Generated|\[ERROR\]|BUILD (SUCCESS|FAILURE)' "$log" \
  | grep -a -v -E 'MINION :|Picked up' | sed -E 's/^[-\\|/]+//'
echo "pit-part $run $part/$parts: $(($(date +%s) - start)) s, Maven exit code $rc"
exit $rc
