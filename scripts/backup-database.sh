#!/bin/sh
set -eu

: "${BACKUP_DIR:?BACKUP_DIR must be set}"
: "${POSTGRES_DB:?POSTGRES_DB must be set}"
: "${POSTGRES_USER:?POSTGRES_USER must be set}"
: "${POSTGRES_PASSWORD:?POSTGRES_PASSWORD must be set}"

umask 077
mkdir -p "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR"

today=$(date -u +%F)
backup="$BACKUP_DIR/keycloak-$today.dump"

if [ ! -f "$backup" ]; then
  temporary=$(mktemp "$BACKUP_DIR/.keycloak-XXXXXX")
  trap 'rm -f "$temporary"' EXIT
  trap 'exit 1' HUP INT TERM
  export PGPASSWORD="$POSTGRES_PASSWORD"
  pg_dump -h keycloak-db -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc -f "$temporary"
  pg_restore --list "$temporary" >/dev/null
  mv "$temporary" "$backup"
  trap - EXIT HUP INT TERM
  echo "Created database backup: $backup"
fi

daily=0
weekly=0
last_week=
cd "$BACKUP_DIR"
for file in $(ls -1r keycloak-[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9].dump); do
  if [ "$daily" -lt 4 ]; then
    daily=$((daily + 1))
    continue
  fi

  backup_date=${file#keycloak-}
  backup_date=${backup_date%.dump}
  week=$(date -u -d "$backup_date" +%G-%V)
  if [ "$week" != "$last_week" ] && [ "$weekly" -lt 6 ]; then
    last_week=$week
    weekly=$((weekly + 1))
  else
    rm -- "$file"
    echo "Removed old database backup: $file"
  fi
done
