#!/usr/bin/env bash
# Run deployment and business acceptance on a new, disposable Compose project.
set -euo pipefail

if [ "$#" -ne 1 ]; then
  printf 'Usage: bash scripts/verify_compose.sh OUTPUT_DIR\n' >&2
  exit 2
fi
mkdir -p "$1"
output=$(cd "$1" && pwd)
for artifact in baseline-and-query.json workflow-and-load.json baseline-after-restart.json deployment.json; do
  if [ -e "$output/$artifact" ]; then
    printf 'Use a new evidence directory. Existing file: %s/%s\n' "$output" "$artifact" >&2
    exit 2
  fi
done
cd "$(dirname "$0")/.."

export CABIN_DB_PASSWORD
export CABIN_ROOT_PASSWORD
export CABIN_DEMO_PASSWORD
CABIN_DB_PASSWORD=$(openssl rand -hex 16)
CABIN_ROOT_PASSWORD=$(openssl rand -hex 16)
CABIN_DEMO_PASSWORD=$(openssl rand -hex 16)
export CABIN_BIND_PORT="${CABIN_BIND_PORT:-18080}"

project="cabin-check-$(openssl rand -hex 6)"
compose=(docker compose -f compose.yml -p "$project")
url="http://127.0.0.1:$CABIN_BIND_PORT"

docker info --format '{{.ServerVersion}}' >/dev/null

cleanup() {
  local result=$?
  if [ "$result" -ne 0 ]; then
    "${compose[@]}" ps -a || true
    "${compose[@]}" logs --no-color --tail 80 || true
  fi
  "${compose[@]}" down --volumes --remove-orphans || return 1
}
trap cleanup EXIT

wait_ready() {
  for ((attempt=0; attempt<100; attempt++)); do
    if curl -fsS --max-time 3 "$url/ready" >/dev/null 2>&1; then
      curl -fsS --max-time 3 "$url/health" >/dev/null
      return
    fi
    sleep 2
  done
  printf 'Application never became ready at %s/ready\n' "$url" >&2
  return 1
}

"${compose[@]}" up --build --detach
wait_ready
python3 - "$url" <<'PY'
import re
import sys
from urllib.request import urlopen

url = sys.argv[1]
with urlopen(url + "/", timeout=5) as response:
    html = response.read().decode()
asset = re.search(r'<script[^>]*src="(/assets/[^"]+\.js)"', html)
assert asset, "Built Vue entry script absent from the served HTML"
with urlopen(url + asset.group(1), timeout=5) as response:
    assert "javascript" in response.headers["Content-Type"] and response.read(1)
PY
acceptance_failed=0
python3 scripts/verify.py --url "$url" --load --output "$output/baseline-and-query.json" || acceptance_failed=1
python3 scripts/exercise.py --url "$url" --bulk --output "$output/workflow-and-load.json" || acceptance_failed=1
if [ "$acceptance_failed" -ne 0 ]; then
  exit "$acceptance_failed"
fi

"${compose[@]}" restart app
wait_ready
python3 scripts/verify.py --url "$url" --output "$output/baseline-after-restart.json"

db_version=$("${compose[@]}" exec -T db sh -c 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -ucabin -N -B -e "SELECT VERSION();"')
python3 - "$output" "$db_version" <<'PY'
import json
import platform
import subprocess
import sys
from pathlib import Path

output = Path(sys.argv[1])
before = json.loads((output / "baseline-and-query.json").read_text(encoding="utf-8"))
after = json.loads((output / "baseline-after-restart.json").read_text(encoding="utf-8"))
for key, count in (("monthly", 2880), ("aggregate", 720)):
    assert before[key]["observed_rows"] == after[key]["observed_rows"] == count
    assert before[key]["initial_versions"] == after[key]["initial_versions"], f"{key} versions changed on restart"
summary = {
    "environment": {
        "system": f"{platform.system()} {platform.machine()}",
        "docker": subprocess.check_output(["docker", "version", "--format", "{{.Server.Version}}"], text=True).strip(),
        "compose": subprocess.check_output(["docker", "compose", "version", "--short"], text=True).strip(),
        "mysql": sys.argv[2].strip(),
    },
    "cold_start": {"health": 200, "readiness": 200, "built_vue_asset_served": True},
    "restart": {"health": 200, "readiness": 200, "same_initial_versions": True, "monthly_rows": 2880, "aggregate_rows": 720},
}
(output / "deployment.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
print("Clean deployment and restart verified.")
PY
