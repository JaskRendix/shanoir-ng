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

FAILURES=0
NGINX_BASE="https://shanoir-ng-nginx"
TEST_USER="${SHANOIR_TEST_USER:-shanoir-admin}"
TEST_PASS="${SHANOIR_TEST_PASSWORD:-Ch4ng3M3!@2025}"

# Study members are stored by ms studies (master) and copied into ms datasets
# through RabbitMQ (study-user-exchange). NG_v2.20.0 datasets cannot read these
# messages; NG_v2.20.1 fixes the reader and repairs the stale copy with the
# migration datasets/0088_study_users_update.sql.

admin_token() {
    docker exec shanoir-ng-nginx curl -s -X POST \
        "http://keycloak:8080/auth/realms/shanoir-ng/protocol/openid-connect/token" \
        --data-urlencode "client_id=shanoir-swagger" \
        --data-urlencode "username=${TEST_USER}" \
        --data-urlencode "password=${TEST_PASS}" \
        --data-urlencode "grant_type=password" | jq -r '.access_token // empty'
}

# Create a study as admin; with an empty member list, ms studies adds the
# caller as member (CAN_SEE_ALL, CAN_DOWNLOAD, CAN_IMPORT, CAN_ADMINISTRATE).
# Prints the new study id.
create_study() {
    local token body
    token=$(admin_token)
    [ -n "$token" ] || { echo "no admin token" >&2; return 1; }
    body=$(curl -4sk --fail-with-body --max-time 30 -X POST "${NGINX_BASE}/shanoir-ng/studies/studies" \
        -H "Authorization: Bearer ${token}" -H "Content-Type: application/json" \
        -d "$(jq -nc --arg n "$1-$(date +%s)" '{
              name: $n, startDate: "2026-01-01T00:00:00Z", endDate: "2027-12-31T00:00:00Z",
              studyStatus: "IN_PROGRESS", studyType: "CLINICAL", clinical: false,
              downloadableByDefault: false, visibleByDefault: false, withExamination: true,
              challenge: false, studyCardPolicy: "DISABLED", studyUserList: []
            }')") || { echo "study creation failed: $body" >&2; return 1; }
    echo "$body" | jq -er '.id'
}

# Members of a study in one database: "user_id rights" per line, sorted.
study_members() {
    docker exec database sh -c "mariadb -uroot -p\"\$MARIADB_ROOT_PASSWORD\" -N -e \"
        SELECT su.user_id, GROUP_CONCAT(r.study_user_rights ORDER BY r.study_user_rights)
        FROM $1.study_user su
        LEFT JOIN $1.study_user_study_user_rights r ON r.study_user_id = su.id
        WHERE su.study_id = $2 GROUP BY su.id ORDER BY su.user_id\""
}

members_match() {
    local s d
    s=$(study_members studies "$1")
    d=$(study_members datasets "$1")
    echo "  study $1 members in studies:  ${s:-(none)}" | tr '\n\t' '; '; echo
    echo "  study $1 members in datasets: ${d:-(none)}" | tr '\n\t' '; '; echo
    [ -n "$s" ] && [ "$s" = "$d" ]
}

echo ""
echo "---- Before upgrade: new study member copied to datasets? ----"
STUDY_BEFORE=$(create_study ci-upgrade-before)
sleep 15
if members_match "$STUDY_BEFORE"; then
    echo "[INFO] copies already match before the upgrade: the member repair is not exercised by this pair of tags"
    STALE_BEFORE=
else
    echo "[INFO] datasets copy is stale before the upgrade (expected on NG_v2.20.0)"
    STALE_BEFORE=1
fi

export SHANOIR_IMAGE_TAG="$UPGRADE_TO_TAG"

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

echo ""
echo "---- After upgrade: study members in datasets ----"
if members_match "$STUDY_BEFORE"; then
    echo "[PASS] members of the study created before the upgrade match${STALE_BEFORE:+ (stale copy repaired)}"
else
    echo "[FAIL] members of the study created before the upgrade still differ"
    FAILURES=$((FAILURES + 1))
fi
if STUDY_AFTER=$(create_study ci-upgrade-after); then
    copied=
    for _ in $(seq 1 12); do
        if members_match "$STUDY_AFTER" >/dev/null; then copied=1; break; fi
        sleep 5
    done
    members_match "$STUDY_AFTER" || true
    if [ -n "$copied" ]; then
        echo "[PASS] member of a study created after the upgrade reached datasets"
    else
        echo "[FAIL] member of a study created after the upgrade did not reach datasets within 60s"
        FAILURES=$((FAILURES + 1))
    fi
else
    echo "[FAIL] could not create a study after the upgrade"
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
