#!/usr/bin/env bash
set -euo pipefail
validator="$(dirname "$0")/validate_release_notes.py"
notes="$(mktemp)"
trap 'rm -f "$notes"' EXIT

check_notes() {
    local expected="$1" actual=0
    printf '%s\n' "$2" > "$notes"
    python3 "$validator" "$notes" || actual=$?
    [[ "$actual" == "$expected" ]] || {
        echo "Expected exit $expected, got $actual for $2" >&2
        exit 1
    }
}

check_notes 1 $'# Release\n<!--\nHidden text\n-->'
check_notes 1 $'<!-- hidden -->\n- TODO'
check_notes 0 $'<!-- hidden\ntext -->Visible changes'
check_notes 0 $'Visible changes\n<!-- hidden -->'
