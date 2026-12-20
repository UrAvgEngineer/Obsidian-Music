#!/bin/sh
# Tests every rule in .githooks/pre-commit and .githooks/commit-msg with
# one blocked and one allowed synthetic case. Builds synthetic secrets at
# runtime so this script itself passes all hooks cleanly.

set -eu

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PRE_COMMIT="$REPO_ROOT/.githooks/pre-commit"
COMMIT_MSG="$REPO_ROOT/.githooks/commit-msg"

TMPDIR="$(mktemp -d)"
trap 'rm -rf "$TMPDIR"' EXIT

PASS=0
FAIL=0

SAFE_NAME="test-user"
SAFE_EMAIL="12345+${SAFE_NAME}@users.noreply.github.com"
BAD_EMAIL="person""@""private-domain.invalid"

# Synthetic values constructed dynamically
SYNTH_KEY_HDR="-----BEG""IN RSA PRIVATE KEY-----"
SYNTH_AIZA="AI""za$(printf '0%.0s' 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5)"
SYNTH_GH="gh""p_$(printf 'a%.0s' 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6)"
SYNTH_GH_PAT="github_""pat_$(printf 'A%.0s' 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4)"
SYNTH_AWS="AK""IA$(printf 'A%.0s' 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6)"
SYNTH_COOKIE="sp_""dc=$(printf 'x%.0s' 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8)"
SYNTH_BAD_HOME="/ho""me/realperson/file.txt"
SYNTH_BAD_WIN_ESC="C:\\\\Us""ers\\\\realperson\\\\file.txt"
SYNTH_OK_WIN_ESC="C:\\\\Us""ers\\\\...\\\\file.txt"
SYNTH_OK_HOME="/ho""me/.../file.txt"
SYNTH_BAD_IPV4="10"".""42"".""7"".""9"
SYNTH_BAD_IPV4_AFTER_LOOPBACK="127.0.0.1 10"".""42"".""7"".""9"
SYNTH_BAD_IPV6="fe80"":""1234""::""abcd"
SYNTH_BAD_IPV6_FULL="2606"":""2800"":""0220"":""0001"":""0248"":""1893"":""25c8"":""1946"
SYNTH_OK_IPV6="2001"":""db8""::""1"

setup_repo() {
  dir="$1"
  rm -rf "$dir"
  mkdir -p "$dir"
  git -C "$dir" init -q
  git -C "$dir" config user.name "$SAFE_NAME"
  git -C "$dir" config user.email "$SAFE_EMAIL"
  git -C "$dir" commit --allow-empty -q -m "init"
}

assert_pre_commit() {
  label="$1"
  expect="$2"   # allow | block
  filename="$3"
  content="$4"
  author_email="${5:-$SAFE_EMAIL}"
  committer_email="${6:-$SAFE_EMAIL}"
  forbidden="${7:-}"

  work="$TMPDIR/pc_repo"
  setup_repo "$work"
  mkdir -p "$work/$(dirname "$filename")"
  printf '%s\n' "$content" > "$work/$filename"
  git -C "$work" add "$filename"

  out_file="$TMPDIR/out.txt"
  set +e
  (cd "$work" && \
    GIT_AUTHOR_NAME="$SAFE_NAME" GIT_AUTHOR_EMAIL="$author_email" \
    GIT_COMMITTER_NAME="$SAFE_NAME" GIT_COMMITTER_EMAIL="$committer_email" \
    sh "$PRE_COMMIT" > "$out_file" 2>&1)
  rc=$?
  set -e
  out="$(cat "$out_file")"

  if [ "$expect" = "block" ] && [ "$rc" -ne 0 ]; then
    if [ -n "$forbidden" ] && printf '%s' "$out" | grep -qF -e "$forbidden"; then
      echo "FAIL [$label]: blocked, but leaked detected value in stderr/stdout"
      FAIL=$((FAIL + 1))
    else
      echo "PASS [$label]: blocked (rc=$rc)"
      PASS=$((PASS + 1))
    fi
  elif [ "$expect" = "allow" ] && [ "$rc" -eq 0 ]; then
    echo "PASS [$label]: allowed"
    PASS=$((PASS + 1))
  else
    echo "FAIL [$label]: expected=$expect rc=$rc out=$out"
    FAIL=$((FAIL + 1))
  fi
}

assert_commit_msg() {
  label="$1"
  expect="$2"
  msg="$3"
  forbidden="${4:-}"

  msg_file="$TMPDIR/msg.txt"
  printf '%s\n' "$msg" > "$msg_file"
  out_file="$TMPDIR/out.txt"
  set +e
  sh "$COMMIT_MSG" "$msg_file" > "$out_file" 2>&1
  rc=$?
  set -e
  out="$(cat "$out_file")"

  if [ "$expect" = "block" ] && [ "$rc" -ne 0 ]; then
    if [ -n "$forbidden" ] && printf '%s' "$out" | grep -qF -e "$forbidden"; then
      echo "FAIL [$label]: blocked, but leaked detected value in stderr/stdout"
      FAIL=$((FAIL + 1))
    else
      echo "PASS [$label]: blocked (rc=$rc)"
      PASS=$((PASS + 1))
    fi
  elif [ "$expect" = "allow" ] && [ "$rc" -eq 0 ]; then
    echo "PASS [$label]: allowed"
    PASS=$((PASS + 1))
  else
    echo "FAIL [$label]: expected=$expect rc=$rc out=$out"
    FAIL=$((FAIL + 1))
  fi
}

echo "=== pre-commit tests ==="
assert_pre_commit "pc author email blocked"     block "a.txt" "hello" "$BAD_EMAIL" "$SAFE_EMAIL" "$BAD_EMAIL"
assert_pre_commit "pc author email allowed"     allow "a.txt" "hello" "$SAFE_EMAIL" "$SAFE_EMAIL"
assert_pre_commit "pc committer email blocked"  block "a.txt" "hello" "$SAFE_EMAIL" "$BAD_EMAIL" "$BAD_EMAIL"
assert_pre_commit "pc committer email allowed"  allow "a.txt" "hello" "$SAFE_EMAIL" "ci@example.com"
assert_pre_commit "pc private key blocked (test file)" block "app/src/test/FakeTest.kt" "$SYNTH_KEY_HDR" "$SAFE_EMAIL" "$SAFE_EMAIL" "$SYNTH_KEY_HDR"
assert_pre_commit "pc private key allowed (clean)"     allow "app/src/test/FakeTest.kt" "val ok = true"
assert_pre_commit "pc API key blocked (doc file)"      block "docs/note.md" "key=$SYNTH_AIZA" "$SAFE_EMAIL" "$SAFE_EMAIL" "$SYNTH_AIZA"
assert_pre_commit "pc gh token blocked (.github)"      block ".github/sample.yml" "tok: $SYNTH_GH" "$SAFE_EMAIL" "$SAFE_EMAIL" "$SYNTH_GH"
assert_pre_commit "pc github_pat blocked"              block "tok.txt" "tok=$SYNTH_GH_PAT" "$SAFE_EMAIL" "$SAFE_EMAIL" "$SYNTH_GH_PAT"
assert_pre_commit "pc plus-prefixed added line blocked" block "plus.txt" "+$SYNTH_GH_PAT" "$SAFE_EMAIL" "$SAFE_EMAIL" "$SYNTH_GH_PAT"
assert_pre_commit "pc plus-prefixed clean line allowed" allow "plus.txt" "++counter"
assert_pre_commit "pc aws key blocked"                 block "cfg.txt" "$SYNTH_AWS" "$SAFE_EMAIL" "$SAFE_EMAIL" "$SYNTH_AWS"
assert_pre_commit "pc token placeholder allowed"       allow "docs/note.md" "key=<API_KEY_HERE>"
assert_pre_commit "pc cookie blocked"                  block "c.txt" "$SYNTH_COOKIE" "$SAFE_EMAIL" "$SAFE_EMAIL" "$SYNTH_COOKIE"
assert_pre_commit "pc cookie placeholder allowed"      allow "c.txt" "sp_""dc=<REDACTED>"
assert_pre_commit "pc body email blocked"              block "b.txt" "contact: $BAD_EMAIL" "$SAFE_EMAIL" "$SAFE_EMAIL" "$BAD_EMAIL"
assert_pre_commit "pc example.com email allowed"       allow "b.txt" "contact: sample@example.com"
assert_pre_commit "pc home path blocked"               block "p.txt" "path=$SYNTH_BAD_HOME" "$SAFE_EMAIL" "$SAFE_EMAIL" "realperson"
assert_pre_commit "pc escaped win home blocked"        block "p.txt" "path=$SYNTH_BAD_WIN_ESC" "$SAFE_EMAIL" "$SAFE_EMAIL" "realperson"
assert_pre_commit "pc escaped win placeholder allowed" allow "p.txt" "path=$SYNTH_OK_WIN_ESC"
assert_pre_commit "pc home placeholder allowed"        allow "p.txt" "path=$SYNTH_OK_HOME"
assert_pre_commit "pc package path features/home/data allowed" allow "docs/note.md" "app/src/main/java/com/varun/obsidian/features/home/data/Repo.kt"
assert_pre_commit "pc ipv4 blocked"                    block "i.txt" "host=$SYNTH_BAD_IPV4" "$SAFE_EMAIL" "$SAFE_EMAIL" "$SYNTH_BAD_IPV4"
assert_pre_commit "pc ipv4 after loopback blocked"     block "i.txt" "hosts=$SYNTH_BAD_IPV4_AFTER_LOOPBACK" "$SAFE_EMAIL" "$SAFE_EMAIL" "$SYNTH_BAD_IPV4"
assert_pre_commit "pc ipv4 loopback allowed"           allow "i.txt" "host=127.0.0.1"
assert_pre_commit "pc ipv4 rfc5737 allowed"            allow "i.txt" "host=192.0.2.10"
assert_pre_commit "pc ipv6 blocked"                    block "i6.txt" "host=$SYNTH_BAD_IPV6" "$SAFE_EMAIL" "$SAFE_EMAIL" "$SYNTH_BAD_IPV6"
assert_pre_commit "pc ipv6 full blocked"               block "i6.txt" "host=$SYNTH_BAD_IPV6_FULL" "$SAFE_EMAIL" "$SAFE_EMAIL" "$SYNTH_BAD_IPV6_FULL"
assert_pre_commit "pc ipv6 loopback allowed"           allow "i6.txt" "host=::1"
assert_pre_commit "pc ipv6 rfc3849 allowed"            allow "i6.txt" "host=$SYNTH_OK_IPV6"
assert_pre_commit "pc kotlin UpdateInfo::class.java allowed" allow "Code.kt" "val c = UpdateInfo::class.java"
assert_pre_commit "pc kotlin .map(::describe) allowed"       allow "Code.kt" "list.map(::describe)"
assert_pre_commit "pc cpp std::array allowed"                allow "native.cpp" "std::array<int, 4> a;"
assert_pre_commit "pc pre-commit does not self-match"   allow ".githooks/pre-commit" "$(cat "$PRE_COMMIT")"
assert_pre_commit "pc commit-msg does not self-match"   allow ".githooks/commit-msg" "$(cat "$COMMIT_MSG")"

echo ""
echo "=== commit-msg tests ==="
assert_commit_msg "cm private key blocked"      block "fix: $SYNTH_KEY_HDR" "$SYNTH_KEY_HDR"
assert_commit_msg "cm api key blocked"          block "fix: $SYNTH_AIZA" "$SYNTH_AIZA"
assert_commit_msg "cm github_pat blocked"       block "fix: $SYNTH_GH_PAT" "$SYNTH_GH_PAT"
assert_commit_msg "cm cookie blocked"           block "fix: $SYNTH_COOKIE" "$SYNTH_COOKIE"
assert_commit_msg "cm email blocked"            block "fix: report by $BAD_EMAIL" "$BAD_EMAIL"
assert_commit_msg "cm example.com allowed"      allow "fix: sample by user@example.com"
assert_commit_msg "cm home path blocked"        block "fix: path $SYNTH_BAD_HOME" "realperson"
assert_commit_msg "cm escaped win home blocked" block "fix: path $SYNTH_BAD_WIN_ESC" "realperson"
assert_commit_msg "cm home placeholder allowed" allow "fix: path $SYNTH_OK_HOME"
assert_commit_msg "cm ipv4 blocked"             block "fix: host $SYNTH_BAD_IPV4" "$SYNTH_BAD_IPV4"
assert_commit_msg "cm ipv4 after loopback blocked" block "fix: hosts $SYNTH_BAD_IPV4_AFTER_LOOPBACK" "$SYNTH_BAD_IPV4"
assert_commit_msg "cm ipv4 loopback allowed"    allow "fix: host 127.0.0.1"
assert_commit_msg "cm ipv4 rfc5737 allowed"     allow "fix: host 203.0.113.5"
assert_commit_msg "cm ipv6 blocked"             block "fix: host $SYNTH_BAD_IPV6" "$SYNTH_BAD_IPV6"
assert_commit_msg "cm ipv6 full blocked"        block "fix: host $SYNTH_BAD_IPV6_FULL" "$SYNTH_BAD_IPV6_FULL"
assert_commit_msg "cm ipv6 rfc3849 allowed"     allow "fix: host $SYNTH_OK_IPV6"
assert_commit_msg "cm code UpdateInfo::class.java allowed" allow "fix: check UpdateInfo::class.java"
assert_commit_msg "cm code .map(::describe) allowed"       allow "fix: use .map(::describe)"
assert_commit_msg "cm code std::array allowed"             allow "fix: switch to std::array"

echo ""
echo "Hook test summary: PASS=$PASS FAIL=$FAIL"
[ "$FAIL" -eq 0 ]
