#!/usr/bin/env bash
# Script test for scripts/function-families.java (#69, ADR-0025 "Families", F-15): the build-time
# generator that merges the function families. It runs the generator on temp trees built from the
# fixtures in scripts/test/function-families/:
#
#   java scripts/function-families.java catalogue <function-catalogue.json> <input>...
#   java scripts/function-families.java index <the index's Java source> <input>...
#
# An input is a directory, whose files the generator lists as the build passes it (the family
# files <family>.json; the runtime sources, of which the <Family>Family.java count), or one such
# file. Exit 0 means the output is written; any other exit
# fails the build. The order of the files, listed or given, never shows in an output; the test
# gives them in seeded orders, so it does not depend on how a filesystem lists a directory.
# The fixture families are alpha, beta and gamma: their names interleave (apple banana cherry kiwiB
# kiwia melon melonBall zucchini, in UTF-16 order).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
tool=$here/../function-families.java
fixtures=$here/function-families
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fails=0
check() { if [ "$2" != "$3" ]; then echo "FAIL $1: expected '$3' got '$2'"; fails=1; else echo "ok   $1"; fi; }

# add <tree> <family>: the family's two files, one per directory
add() {
  local type
  type="$(printf '%s' "${2:0:1}" | tr '[:lower:]' '[:upper:]')${2:1}Family"
  cp "$fixtures/catalogue/$2.json" "$1/catalogue/"
  cp "$fixtures/runtime/$type.java" "$1/runtime/"
}
# tree <family>...: a fresh tree with a runtime source that is no family file, and the families'
# files; prints its path
tree() {
  local t f
  t=$(mktemp -d -p "$tmp")
  mkdir -p "$t/catalogue" "$t/runtime" "$t/out"
  cp "$fixtures/runtime/Projection.java" "$t/runtime/"
  for f in "$@"; do add "$t" "$f"; done
  echo "$t"
}
# generate <output dir> <mode> <input>...: the generator into the mode's output in <output dir>
# (function-catalogue.json, FamilyIndex.java), its stdout and stderr into
# <output dir>/<mode>.log; prints the exit code
generate() {
  local dir=$1 mode=$2 out
  shift 2
  case $mode in
    catalogue) out=function-catalogue.json ;;
    index) out=FamilyIndex.java ;;
  esac
  mkdir -p "$dir"
  "$java" "$tool" "$mode" "$dir/$out" "$@" > "$dir/$mode.log" 2>&1
  echo $?
}
# run <tree> <mode>: the generator over the mode's directory, as the build runs it, into <tree>/out
run() {
  case $2 in
    catalogue) generate "$1/out" "$2" "$1/catalogue" ;;
    index) generate "$1/out" "$2" "$1/runtime" ;;
  esac
}
failed() { if [ "$1" = 0 ]; then echo 0; else echo non-zero; fi; }
same() { if cmp -s "$1" "$2"; then echo same; else echo differ; fi; }
# sources <tree>: every source file of the tree with its checksum, the outputs left out
sources() { (cd "$1" && find catalogue runtime -type f | LC_ALL=C sort | while read -r f; do echo "$f $(cksum < "$f")"; done); }

# the types of $2... that the index names
names() { local out=$1 t; shift; for t in "$@"; do if grep -qw "$t" "$out" 2>/dev/null; then printf '%s ' "$t"; fi; done; }

aNewFamilyNeedsOnlyItsOwnFiles() {
  local c=aNewFamilyNeedsOnlyItsOwnFiles t m
  t=$(tree alpha beta)
  for m in catalogue index; do check "$c: alpha, beta: $m exit" "$(run "$t" $m)" 0; done
  check "$c: alpha, beta: catalogue" "$(same "$fixtures/expected/alpha-beta.json" "$t/out/function-catalogue.json")" same
  check "$c: alpha, beta: index" "$(names "$t/out/FamilyIndex.java" AlphaFamily BetaFamily GammaFamily Projection)" \
    "AlphaFamily BetaFamily "

  # gamma's two files, and nothing else, added
  add "$t" gamma
  for m in catalogue index; do check "$c: gamma added: $m exit" "$(run "$t" $m)" 0; done
  check "$c: gamma added: catalogue" "$(same "$fixtures/expected/alpha-beta-gamma.json" "$t/out/function-catalogue.json")" same
  check "$c: gamma added: index" "$(names "$t/out/FamilyIndex.java" AlphaFamily BetaFamily GammaFamily Projection)" \
    "AlphaFamily BetaFamily GammaFamily "
  # the generator writes its outputs only
  check "$c: the sources are the fixtures, unchanged" "$(sources "$t")" "$(sources "$(tree alpha beta gamma)")"
}

# shuffle <array name>: the array in a Fisher-Yates order of the seeded RANDOM, in place (no
# subshell, so that every call goes on with the same sequence)
shuffle() {
  local -n items=$1
  local j k swap
  for ((j = ${#items[@]} - 1; j > 0; j--)); do
    k=$((RANDOM % (j + 1)))
    swap=${items[j]}
    items[j]=${items[k]}
    items[k]=$swap
  done
}
# byName <item>...: "yes" when the items are in name order
byName() { if [ "$(printf '%s\n' "$@")" = "$(printf '%s\n' "$@" | LC_ALL=C sort)" ]; then echo yes; else echo no; fi; }

theMergeIgnoresListingOrder() {
  local c=theMergeIgnoresListingOrder t i out exits="" catalogues="" indexes="" outOfOrder=""
  t=$(tree alpha beta gamma)
  # the directories, as the build passes them: what every order of the files must give
  exits+="$(run "$t" catalogue) $(run "$t" index) "
  local -a catalogue=("$t/catalogue/alpha.json" "$t/catalogue/beta.json" "$t/catalogue/gamma.json")
  local -a index=("$t/runtime/AlphaFamily.java" "$t/runtime/BetaFamily.java" "$t/runtime/GammaFamily.java")
  RANDOM=69
  for ((i = 1; i <= 8; i++)); do
    shuffle catalogue
    shuffle index
    if [ "$(byName "${catalogue[@]}")" = no ]; then outOfOrder+="catalogue "; fi
    if [ "$(byName "${index[@]}")" = no ]; then outOfOrder+="index "; fi
    out=$t/given$i
    exits+="$(generate "$out" catalogue "${catalogue[@]}") "
    exits+="$(generate "$out" index "${index[@]}") "
    catalogues+="$(same "$fixtures/expected/alpha-beta-gamma.json" "$out/function-catalogue.json") "
    indexes+="$(same "$t/out/FamilyIndex.java" "$out/FamilyIndex.java") "
  done
  # witness: every mode got its files out of name order in some run, so an order would show
  check "$c: witness: the modes given their files out of name order" \
    "$(for m in catalogue index; do case " $outOfOrder" in *" $m "*) printf '%s ' $m ;; esac; done)" \
    "catalogue index "
  check "$c: every exit" "$exits" "$(printf '0 %.0s' {1..18})"
  check "$c: the directory's catalogue is the canonical merge" \
    "$(same "$fixtures/expected/alpha-beta-gamma.json" "$t/out/function-catalogue.json")" same
  check "$c: the directory's index" "$(names "$t/out/FamilyIndex.java" AlphaFamily BetaFamily GammaFamily Projection)" \
    "AlphaFamily BetaFamily GammaFamily "
  check "$c: every order's catalogue is the canonical merge" "$catalogues" "$(printf 'same %.0s' {1..8})"
  check "$c: every order's index is the directory's, byte for byte" "$indexes" "$(printf 'same %.0s' {1..8})"
}

aNameInTwoFamiliesFailsTheBuild() {
  local c=aNameInTwoFamiliesFailsTheBuild t name
  # apple is alpha's, zucchini beta's: the first and the last name
  for name in apple zucchini; do
    t=$(tree alpha beta)
    check "$c: witness: alpha, beta build" "$(run "$t" catalogue)" 0
    printf '{\n  "%s": {\n    "executionKind": "single",\n    "portable": true\n  }\n}\n' "$name" \
      > "$t/catalogue/delta.json"
    check "$c: $name in delta.json too: exit" "$(failed "$(run "$t" catalogue)")" non-zero
    check "$c: $name in delta.json too: the message names it" \
      "$(grep -qw "$name" "$t/out/catalogue.log" && echo yes || echo no)" yes
  done
}

# gamma.json, valid JSON but not in canonical form (ADR-0010) in one way
notCanonical() {
  local canonical=$fixtures/catalogue/gamma.json
  case $1 in
    unsortedMembers)
      printf '{\n  "cherry": {\n    "executionKind": "single",\n    "portable": true,\n    "inputs": [\n      {\n        "name": "value"\n      }\n    ]\n  }\n}\n' ;;
    unsortedNames)
      printf '{\n  "date": {\n    "executionKind": "single",\n    "portable": true\n  },\n  "cherry": {\n    "executionKind": "single",\n    "portable": true\n  }\n}\n' ;;
    emptyArray)
      printf '{\n  "cherry": {\n    "executionKind": "single",\n    "inputs": [\n      {\n        "name": "value"\n      }\n    ],\n    "params": [],\n    "portable": true\n  }\n}\n' ;;
    noFinalLf) printf '%s' "$(cat "$canonical")" ;;
    crlf) sed 's/$/\r/' "$canonical" ;;
    fourSpaces) sed 's/^\( *\)/\1\1/' "$canonical" ;;
    bom) printf '\357\273\277'; cat "$canonical" ;;
    compact) tr -d ' \n' < "$canonical"; echo ;;
  esac
}

aFamilyFileNotCanonicalFailsTheBuild() {
  local c=aFamilyFileNotCanonicalFailsTheBuild t way
  t=$(tree alpha beta gamma)
  # witness: canonical files build, beta's {} table default and escapes included
  check "$c: witness: alpha, beta, gamma build" "$(run "$t" catalogue)" 0
  check "$c: witness: the merge" "$(same "$fixtures/expected/alpha-beta-gamma.json" "$t/out/function-catalogue.json")" same
  for way in unsortedMembers unsortedNames emptyArray noFinalLf crlf fourSpaces bom compact; do
    t=$(tree alpha beta gamma)
    notCanonical $way > "$t/catalogue/gamma.json"
    check "$c: gamma.json $way: exit" "$(failed "$(run "$t" catalogue)")" non-zero
    check "$c: gamma.json $way: the message names the file" \
      "$(grep -q 'gamma\.json' "$t/out/catalogue.log" && echo yes || echo no)" yes
  done
}

aNewFamilyNeedsOnlyItsOwnFiles
theMergeIgnoresListingOrder
aNameInTwoFamiliesFailsTheBuild
aFamilyFileNotCanonicalFailsTheBuild
exit $fails
