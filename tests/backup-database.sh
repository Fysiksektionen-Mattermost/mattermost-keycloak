#!/bin/sh
set -eu

root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
test_dir=$(mktemp -d)
trap 'rm -rf "$test_dir"' EXIT
mkdir -p "$test_dir/bin" "$test_dir/backups with spaces"

cat >"$test_dir/bin/date" <<'EOF'
#!/bin/sh
if [ "$*" = "-u +%F" ]; then
  echo "$TEST_TODAY"
else
  case "$3" in
    2026-03-26|2026-03-25) echo 2026-13 ;;
    2026-03-19) echo 2026-12 ;;
    2026-03-12) echo 2026-11 ;;
    2026-03-05) echo 2026-10 ;;
    2026-02-26) echo 2026-09 ;;
    2026-02-19) echo 2026-08 ;;
    2026-02-12) echo 2026-07 ;;
    *) echo "Unexpected date: $*" >&2; exit 1 ;;
  esac
fi
EOF
cat >"$test_dir/bin/pg_dump" <<'EOF'
#!/bin/sh
echo called >>"$CALL_LOG"
while [ "$1" != "-f" ]; do shift; done
echo dump >"$2"
exit "${FAIL_DUMP:-0}"
EOF
cat >"$test_dir/bin/pg_restore" <<'EOF'
#!/bin/sh
exit "${FAIL_RESTORE:-0}"
EOF
chmod +x "$test_dir/bin/date" "$test_dir/bin/pg_dump" "$test_dir/bin/pg_restore"

export PATH="$test_dir/bin:$PATH"
export BACKUP_DIR="$test_dir/backups with spaces"
export POSTGRES_DB=keycloak POSTGRES_USER=keycloak POSTGRES_PASSWORD=test
export CALL_LOG="$test_dir/calls" TEST_TODAY=2026-03-30
for day in 2026-03-29 2026-03-28 2026-03-27 2026-03-26 2026-03-25 \
  2026-03-19 2026-03-12 2026-03-05 2026-02-26 2026-02-19 2026-02-12; do
  echo dump >"$BACKUP_DIR/keycloak-$day.dump"
done
echo unrelated >"$BACKUP_DIR/keep.txt"

sh "$root/scripts/backup-database.sh" >/dev/null
printf '%s\n' \
  keep.txt \
  keycloak-2026-02-19.dump keycloak-2026-02-26.dump \
  keycloak-2026-03-05.dump keycloak-2026-03-12.dump \
  keycloak-2026-03-19.dump keycloak-2026-03-26.dump \
  keycloak-2026-03-27.dump keycloak-2026-03-28.dump \
  keycloak-2026-03-29.dump keycloak-2026-03-30.dump >"$test_dir/expected"
LC_ALL=C ls -1 "$BACKUP_DIR" >"$test_dir/actual"
diff -u "$test_dir/expected" "$test_dir/actual"

FAIL_DUMP=1 sh "$root/scripts/backup-database.sh" >/dev/null
[ "$(wc -l <"$CALL_LOG" | tr -d ' ')" = 1 ]

export TEST_TODAY=2026-03-31
if FAIL_DUMP=1 sh "$root/scripts/backup-database.sh" >/dev/null 2>&1; then
  echo "Failed dump unexpectedly succeeded" >&2
  exit 1
fi
if FAIL_RESTORE=1 sh "$root/scripts/backup-database.sh" >/dev/null 2>&1; then
  echo "Invalid dump unexpectedly succeeded" >&2
  exit 1
fi
LC_ALL=C ls -1A "$BACKUP_DIR" >"$test_dir/actual"
diff -u "$test_dir/expected" "$test_dir/actual"
echo "Backup rotation tests passed"
