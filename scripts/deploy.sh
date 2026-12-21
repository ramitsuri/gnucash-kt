#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
ENV_FILE="${SCRIPT_DIR}/deploy.env"

# Pre-scan --env so it overrides defaults before sourcing
PREV=""
for arg in "$@"; do
    if [ "${PREV}" = "--env" ]; then
        ENV_FILE="$arg"
        break
    fi
    PREV="$arg"
done

if [ -f "${ENV_FILE}" ]; then
    # shellcheck disable=SC1090
    source "${ENV_FILE}"
fi

DEPLOY_HOST="${DEPLOY_HOST:-}"
DEPLOY_DIR="${DEPLOY_DIR:-gnucash-server}"
DEPLOY_PORT="${DEPLOY_PORT:-8001}"
DEPLOY_CONTAINER_NAME="${DEPLOY_CONTAINER_NAME:-gnu-cash-kt}"
DEPLOY_LEDGER_NAME="${DEPLOY_LEDGER_NAME:-v1.0.gnucash}"
DEPLOY_CONFIG_PATH="${DEPLOY_CONFIG_PATH:-${REPO_ROOT}/input/config.json}"

SKIP_BUILD=false
SYNC_CONFIG=false
RUN_REGEN=true
SWAP_LEDGER=""
ASSUME_YES=false

usage() {
    cat <<EOF
Usage: ./scripts/deploy.sh [OPTIONS]

Builds the fat JAR, uploads docker files + app.jar to Ubuntu, restarts the
container, and checks /api/health, /api/integrity, and report regeneration.
Never overwrites the remote ledger file unless --swap-ledger is passed.

Configuration (put defaults in scripts/deploy.env or pass --env FILE):
  DEPLOY_HOST            SSH target, e.g. ramit@ubuntu-host (required)
  DEPLOY_DIR             Remote directory (default: gnucash-server)
  DEPLOY_PORT            Published HTTP port on Ubuntu (default: 8001)
  DEPLOY_CONTAINER_NAME  Docker container name (default: gnu-cash-kt)
  DEPLOY_LEDGER_NAME     Ledger filename inside remote input/ (default: v1.0.gnucash)
  DEPLOY_CONFIG_PATH     Local config.json path (default: input/config.json)

Options:
  --env FILE             Load config from FILE instead of scripts/deploy.env
  --skip-build           Reuse existing build/libs/GnuCashReports-*-all.jar
  --sync-config          Overwrite remote input/config.json with DEPLOY_CONFIG_PATH
  --swap-ledger PATH     Back up existing remote ledger, copy PATH to remote
                         input/\${DEPLOY_LEDGER_NAME}, restart, and regenerate
  --no-regen             Skip POST /api/reports/regenerate after startup
  -y, --yes              Skip confirmation prompt for --swap-ledger
  -h, --help             Show this help message
EOF
}

while [ $# -gt 0 ]; do
    case "$1" in
        --env)
            if [ $# -lt 2 ]; then
                echo "Error: --env requires a file path." >&2
                exit 1
            fi
            shift 2
            ;;
        --skip-build)
            SKIP_BUILD=true
            shift
            ;;
        --sync-config)
            SYNC_CONFIG=true
            shift
            ;;
        --swap-ledger)
            if [ $# -lt 2 ]; then
                echo "Error: --swap-ledger requires a file path." >&2
                exit 1
            fi
            SWAP_LEDGER="$2"
            shift 2
            ;;
        --no-regen)
            RUN_REGEN=false
            shift
            ;;
        -y|--yes)
            ASSUME_YES=true
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Error: unknown option '$1'." >&2
            usage >&2
            exit 1
            ;;
    esac
done

if [ -z "${DEPLOY_HOST}" ]; then
    echo "Error: DEPLOY_HOST is not set. Copy scripts/deploy.env.example to scripts/deploy.env and fill it in." >&2
    exit 1
fi

if [ -n "${SWAP_LEDGER}" ] && [ ! -f "${SWAP_LEDGER}" ]; then
    echo "Error: ledger file not found: ${SWAP_LEDGER}" >&2
    exit 1
fi

if [ -n "${SWAP_LEDGER}" ] && [ "${ASSUME_YES}" = false ]; then
    echo "This will back up and replace ${DEPLOY_HOST}:${DEPLOY_DIR}/input/${DEPLOY_LEDGER_NAME}"
    echo "with ${SWAP_LEDGER}."
    read -r -p "Continue? [y/N] " reply
    case "${reply}" in
        y|Y|yes|YES) ;;
        *)
            echo "Cancelled."
            exit 0
            ;;
    esac
fi

if [ "${SKIP_BUILD}" = false ]; then
    echo "==> Building fat JAR"
    (cd "${REPO_ROOT}" && ./gradlew shadowJar)
fi

JAR_PATH="$(ls -t "${REPO_ROOT}"/build/libs/GnuCashReports-*-all.jar 2>/dev/null | head -n 1 || true)"
if [ -z "${JAR_PATH}" ] || [ ! -f "${JAR_PATH}" ]; then
    echo "Error: could not find build/libs/GnuCashReports-*-all.jar." >&2
    exit 1
fi
echo "==> Using JAR: ${JAR_PATH}"

echo "==> Ensuring remote directories on ${DEPLOY_HOST}:${DEPLOY_DIR}"
ssh "${DEPLOY_HOST}" "mkdir -p '${DEPLOY_DIR}/input' '${DEPLOY_DIR}/output'"

echo "==> Uploading docker config and app.jar"
scp \
    "${REPO_ROOT}/docker/Dockerfile" \
    "${REPO_ROOT}/docker/docker-compose.yml" \
    "${REPO_ROOT}/docker/nginx.conf" \
    "${REPO_ROOT}/docker/supervisord.conf" \
    "${DEPLOY_HOST}:${DEPLOY_DIR}/"

# Upload to a temp file and move into place so a failed transfer doesn't leave a broken jar
scp "${JAR_PATH}" "${DEPLOY_HOST}:${DEPLOY_DIR}/app.jar.tmp"
ssh "${DEPLOY_HOST}" "mv '${DEPLOY_DIR}/app.jar.tmp' '${DEPLOY_DIR}/app.jar'"

REMOTE_CONFIG_EXISTS="$(ssh "${DEPLOY_HOST}" "test -f '${DEPLOY_DIR}/input/config.json' && echo yes || echo no")"
if [ "${SYNC_CONFIG}" = true ] || [ "${REMOTE_CONFIG_EXISTS}" = "no" ]; then
    if [ ! -f "${DEPLOY_CONFIG_PATH}" ]; then
        echo "Error: config.json not found at ${DEPLOY_CONFIG_PATH}." >&2
        exit 1
    fi
    echo "==> Uploading input/config.json"
    scp "${DEPLOY_CONFIG_PATH}" "${DEPLOY_HOST}:${DEPLOY_DIR}/input/config.json"
else
    echo "==> Keeping existing remote input/config.json (pass --sync-config to overwrite)"
fi

if [ -n "${SWAP_LEDGER}" ]; then
    TIMESTAMP="$(date -u +%Y%m%d-%H%M%S)"
    echo "==> Stopping container before swapping ledger"
    ssh "${DEPLOY_HOST}" "cd '${DEPLOY_DIR}' && docker compose down || true"

    echo "==> Backing up existing remote ledger (if present)"
    ssh "${DEPLOY_HOST}" "if [ -f '${DEPLOY_DIR}/input/${DEPLOY_LEDGER_NAME}' ]; then cp '${DEPLOY_DIR}/input/${DEPLOY_LEDGER_NAME}' '${DEPLOY_DIR}/input/${DEPLOY_LEDGER_NAME}.pre-swap-${TIMESTAMP}.backup'; fi"

    echo "==> Uploading new ledger to input/${DEPLOY_LEDGER_NAME}"
    scp "${SWAP_LEDGER}" "${DEPLOY_HOST}:${DEPLOY_DIR}/input/${DEPLOY_LEDGER_NAME}.tmp"
    ssh "${DEPLOY_HOST}" "mv '${DEPLOY_DIR}/input/${DEPLOY_LEDGER_NAME}.tmp' '${DEPLOY_DIR}/input/${DEPLOY_LEDGER_NAME}'"
else
    REMOTE_LEDGER_EXISTS="$(ssh "${DEPLOY_HOST}" "test -f '${DEPLOY_DIR}/input/${DEPLOY_LEDGER_NAME}' && echo yes || echo no")"
    if [ "${REMOTE_LEDGER_EXISTS}" = "no" ]; then
        echo "Error: remote ledger ${DEPLOY_DIR}/input/${DEPLOY_LEDGER_NAME} does not exist yet." >&2
        echo "Re-run with --swap-ledger /path/to/your.gnucash for the initial upload." >&2
        exit 1
    fi
fi

echo "==> Writing remote docker-compose .env (port=${DEPLOY_PORT}, container=${DEPLOY_CONTAINER_NAME})"
ssh "${DEPLOY_HOST}" "printf 'CONTAINER_NAME=%s\nHOST_PORT=%s\n' '${DEPLOY_CONTAINER_NAME}' '${DEPLOY_PORT}' > '${DEPLOY_DIR}/.env'"

echo "==> Starting container (rebuilding changed layers and recreating so new app.jar is mounted)"
ssh "${DEPLOY_HOST}" "cd '${DEPLOY_DIR}' && docker compose up --build -d --force-recreate"

echo "==> Waiting for http://127.0.0.1:${DEPLOY_PORT}/api/health"
if ! ssh "${DEPLOY_HOST}" "for i in \$(seq 1 30); do curl -fsS 'http://127.0.0.1:${DEPLOY_PORT}/api/health' >/dev/null 2>&1 && exit 0; sleep 1; done; exit 1"; then
    echo "Error: server did not become healthy within 30s." >&2
    ssh "${DEPLOY_HOST}" "cd '${DEPLOY_DIR}' && docker compose logs --tail 40 && docker compose exec -T gnu-cash-kt tail -n 40 /var/log/supervisor/ktor_stderr.log 2>/dev/null || true"
    exit 1
fi

echo "==> Health"
ssh "${DEPLOY_HOST}" "curl -fsS 'http://127.0.0.1:${DEPLOY_PORT}/api/health'; echo"

echo "==> Integrity"
ssh "${DEPLOY_HOST}" "curl -fsS 'http://127.0.0.1:${DEPLOY_PORT}/api/integrity'; echo"

if [ "${RUN_REGEN}" = true ]; then
    echo "==> Triggering full report regeneration"
    ssh "${DEPLOY_HOST}" "curl -fsS -X POST 'http://127.0.0.1:${DEPLOY_PORT}/api/reports/regenerate' -H 'Content-Type: application/json' -d '{\"fullRegen\": true}'; echo"
    echo "==> Verifying static nginx output (/info.json)"
    ssh "${DEPLOY_HOST}" "curl -fsS 'http://127.0.0.1:${DEPLOY_PORT}/info.json' && echo"
fi

echo "==> Deploy complete."
