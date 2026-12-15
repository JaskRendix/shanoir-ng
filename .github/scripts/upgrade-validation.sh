#!/bin/bash
#
# Upgrade an installed stack to another published image set, then check it.
# Requires a stack installed by bootstrap.sh with the older tag, and a prior
# successful functional-tests.sh run (its lifecycle user is checked after the
# upgrade, as after a restart).
#
# Usage (from repo root):
#   SHANOIR_IMAGE_TAG=<old tag> UPGRADE_TO_TAG=<new tag> \
#       bash .github/scripts/upgrade-validation.sh
#
# The upgrade is what an operator does: switch the image tag, pull, then
# 'docker compose up -d'. database-migrations (SHANOIR_MIGRATION=auto) applies
# the pending migrations before the microservices start, and the microservices
# validate their schema (ddl-auto=validate).

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

: "${UPGRADE_TO_TAG:?UPGRADE_TO_TAG must be set}"
echo "======== Upgrade ${SHANOIR_IMAGE_TAG:-?} -> ${UPGRADE_TO_TAG} ========"
export SHANOIR_IMAGE_TAG="$UPGRADE_TO_TAG"

FAILURES=0

echo ""
echo "---- Pull ${UPGRADE_TO_TAG} images ----"
docker compose pull \
    database database-migrations keycloak-database keycloak \
    users studies datasets import preclinical nifti-conversion \
    solr nginx bids-validator

echo ""
echo "---- docker compose up -d ----"
upgrade_since=$(date -u +%Y-%m-%dT%H:%M:%SZ)
if ! docker compose up -d; then
    echo "[FAIL] docker compose up -d failed; database-migrations log:"
    docker logs database-migrations 2>&1 | tail -50 || true
    exit 1
fi

echo ""
echo "---- Migrations applied during the upgrade ----"
docker logs database-migrations 2>&1 | grep -E '\((done|fail)\)' || echo "(none pending)"

echo ""
echo "---- Every migration of ${UPGRADE_TO_TAG} is recorded ----"
expected=$(docker compose run --rm --no-deps -T --entrypoint bash database-migrations \
    -c 'cd /opt/db-changes && find * -name "*.sql"' | LC_ALL=C sort)
applied=$(docker exec database sh -c \
    'mariadb -uroot -p"$MARIADB_ROOT_PASSWORD" -N -e "SELECT script FROM migrations.migrations"' \
    | LC_ALL=C sort)
missing=$(LC_ALL=C comm -23 <(echo "$expected") <(echo "$applied"))
if [ -z "$missing" ]; then
    echo "[PASS] $(echo "$expected" | wc -l) migrations, all recorded in migrations.migrations"
else
    echo "[FAIL] migrations not recorded:"
    echo "$missing"
    FAILURES=$((FAILURES + 1))
fi

# Same checks as after a restart: microservices started again, admin token,
# GET /users, and the lifecycle user created before the upgrade still there.
echo ""
if ! RESTART_SINCE="$upgrade_since" bash "$SCRIPT_DIR/post-restart-validation.sh"; then
    FAILURES=$((FAILURES + 1))
fi

# Same patterns as the workflow's "Assert no schema/DDL drift" step. The
# containers were recreated by the upgrade, so their logs are post-upgrade only.
echo ""
echo "---- Schema/DDL drift after upgrade ----"
for ms in users studies datasets import preclinical; do
    if docker logs "$ms" 2>&1 | grep -Ei "Schema-validation: missing (table|column)|GenerationTarget encountered exception|Unknown column .* in '(CHECK|FUNCTION)'"; then
        echo "[FAIL] ${ms}: schema/DDL drift after upgrade"
        FAILURES=$((FAILURES + 1))
    fi
done

echo ""
echo "======== Upgrade results: $FAILURES failure(s) ========"
[ "$FAILURES" -eq 0 ]
