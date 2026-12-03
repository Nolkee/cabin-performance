#!/usr/bin/env python3
"""Verify cold start, process recovery and write rollback with disposable local MySQL."""
import argparse
import json
import os
import platform
import secrets
import socket
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

from verify import Client, ROOT, compare


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def await_value(read, timeout, description, process=None):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if process is not None and process.poll() is not None:
            raise RuntimeError(f"{description}: process exited ({process.returncode})")
        value = read()
        if value:
            return value
        time.sleep(.25)
    raise TimeoutError(description)


def stop(process, crash=False):
    if process.poll() is not None:
        return
    if crash:
        process.kill()
    else:
        process.terminate()
    try:
        process.wait(timeout=15)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=10)


def status(url):
    try:
        with urllib.request.urlopen(url, timeout=2) as response:
            return response.status
    except urllib.error.HTTPError as error:
        return error.code
    except (OSError, urllib.error.URLError):
        return None


class Runtime:
    def __init__(self, directory, args):
        self.root = directory
        self.java = args.java
        self.jar = args.jar.resolve(strict=True)
        self.root_password = ""
        self.db_password = secrets.token_hex(24)
        self.demo_password = secrets.token_hex(24)
        self.socket = directory / "mysql.sock"
        self.server_port = port()
        self.port = port()
        while self.port == self.server_port:
            self.port = port()
        self.url = f"http://127.0.0.1:{self.port}"
        self.processes = []
        self.db_args = ["mysqld", "--no-defaults", f"--datadir={directory / 'mysql'}",
                        f"--socket={self.socket}", f"--port={self.server_port}",
                        f"--pid-file={directory / 'mysql.pid'}", "--mysqlx=0", "--bind-address=127.0.0.1",
                        "--character-set-server=utf8mb4", "--collation-server=utf8mb4_bin"]

    def launch(self, args, name, env=None):
        with (self.root / name).open("ab") as log:
            process = subprocess.Popen(args, stdout=log, stderr=subprocess.STDOUT, env=env)
        self.processes.append(process)
        return process

    def query(self, sql, allow_unready=False):
        result = subprocess.run(["mysql", "--no-defaults", "--protocol=SOCKET", f"--socket={self.socket}",
                                 "-uroot", "--batch", "--skip-column-names", "--raw"],
                                env={**os.environ, "MYSQL_PWD": self.root_password}, input=sql,
                                capture_output=True, text=True, timeout=40)
        if result.returncode:
            if allow_unready:
                return None
            raise RuntimeError(result.stderr.strip())
        return result.stdout.strip()

    def database(self):
        with (self.root / "mysql.log").open("ab") as log:
            subprocess.run([*self.db_args, "--initialize-insecure"], stdout=log, stderr=subprocess.STDOUT,
                           check=True, timeout=90)
        bootstrap = self.launch([*self.db_args, "--skip-networking"], "mysql.log")
        await_value(lambda: self.query("SELECT 1;", allow_unready=True), 30, "MySQL socket", bootstrap)
        root_password = secrets.token_hex(24)
        self.query(f"CREATE DATABASE cabin; CREATE USER 'cabin'@'127.0.0.1' IDENTIFIED BY '{self.db_password}';"
                   f"GRANT ALL ON cabin.* TO 'cabin'@'127.0.0.1';"
                   f"ALTER USER 'root'@'localhost' IDENTIFIED BY '{root_password}';")
        self.root_password = root_password
        stop(bootstrap)
        database = self.launch(self.db_args, "mysql.log")
        await_value(lambda: self.query("SELECT 1;", allow_unready=True), 30, "MySQL TCP startup", database)

    def app(self, name):
        jdbc = (f"jdbc:mysql://127.0.0.1:{self.server_port}/cabin"
                "?connectionTimeZone=Asia/Shanghai&socketTimeout=15000&rewriteBatchedStatements=true"
                "&allowPublicKeyRetrieval=true&sslMode=DISABLED")
        env = {**os.environ, "CABIN_DB_URL": jdbc, "CABIN_DB_USER": "cabin", "CABIN_DB_PASSWORD": self.db_password,
               "CABIN_PORT": str(self.port), "CABIN_DEMO_PASSWORD": self.demo_password,
               "CABIN_SEED_DIR": str(ROOT / "data"), "CABIN_SEED_HISTORY": "true"}
        return self.launch([self.java, "-jar", str(self.jar), "--server.address=127.0.0.1"], name, env)

    def record(self, kind, record_id):
        data = self.query(f"SELECT payload FROM cabin.cabin_record WHERE kind='{kind}' AND record_id='{record_id}';")
        return json.loads(data) if data else None

    def result_counts(self, task_id):
        data = self.query(f"SELECT kind, COUNT(*) FROM cabin.cabin_record WHERE "
                          f"(kind='versions' AND record_id='{task_id}') "
                          f"OR (kind IN ('results','sources') AND bucket='{task_id}') GROUP BY kind;")
        counts = {"versions": 0, "results": 0, "sources": 0}
        for line in data.splitlines():
            kind, count = line.split("\t")
            counts[kind] = int(count)
        return counts

    def close(self):
        for process in reversed(self.processes):
            stop(process)


def cold_start(runtime):
    assert runtime.query("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='cabin';") == "0"
    ready = status(runtime.url + "/ready")
    assert ready is None
    # Provision only the schema so the fault can be armed before the first seed run.
    sql = (ROOT / "backend/src/main/resources/db/migration/V001.sql").read_text()
    runtime.query("USE cabin;\n" + sql)
    runtime.query("CREATE TRIGGER cabin.verification_delay BEFORE INSERT ON cabin.cabin_record FOR EACH ROW "
                  "SET @verification_delay = IF(NEW.kind = 'versions', SLEEP(12), 0);")
    first = runtime.app("app-first.log")

    def claimed():
        link = runtime.record("metadata", "seed-task-2025-01")
        task = runtime.record("calculations", link["task_id"]) if link else None
        return task if task and task["status"] == "RUNNING" else None

    task = await_value(claimed, 100, "first initialization task claimed", first)
    task_id = task["task_id"]
    assert status(runtime.url + "/ready") == 503
    stop(first, crash=True)
    assert sum(runtime.result_counts(task_id).values()) == 0
    runtime.query("DROP TRIGGER cabin.verification_delay;")
    print("Interrupted the first initialization task. Waiting for its original lease to expire.", flush=True)
    started = time.monotonic()
    restarted = runtime.app("app-restarted.log")
    await_value(lambda: status(runtime.url + "/ready") == 200, 180, "restarted application ready", restarted)
    elapsed = round(time.monotonic() - started, 2)
    recovered = runtime.record("calculations", task_id)
    assert recovered["status"] == "SUCCEEDED" and recovered["attempts"] == task["attempts"] + 1 == 2
    assert runtime.record("metadata", "baseline-2025-01")["version_id"] == task_id
    assert runtime.record("metadata", "base-seeded")["version"] == "CABIN-1.1"
    assert runtime.record("metadata", "history-seeded")["version"] == "CABIN-1.1"
    counts = runtime.result_counts(task_id)
    assert counts == {"versions": 1, "results": 240, "sources": 240}
    return {"interrupted_status": task["status"], "health_after_restart": status(runtime.url + "/health"),
            "ready_before_restart": 503, "ready_after_restart": 200, "restart_to_ready_s": elapsed,
            "initialization_task_id": task_id, "initialization_trace_id": task["traceId"], "attempts": recovered["attempts"],
            "commit_counts": counts}


def check_rollback(runtime, reviewer):
    payload = {"period_id": "2025-02", "scope_type": "ALL", "scope_id": "CO-SIM", "rule_set_version": "CABIN-1.1"}
    route = "calculations/monthly"
    runtime.query("DELIMITER //\nCREATE TRIGGER cabin.verification_failure BEFORE INSERT ON cabin.cabin_record FOR EACH ROW "
                  "BEGIN IF NEW.kind = 'sources' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'verification-write-failure'; "
                  "END IF; END//\nDELIMITER ;\n")

    def task_ends(task_id):
        state = reviewer.get(f"calculations/{task_id}")
        return state if state["status"] in {"SUCCEEDED", "FAILED"} else None

    key = secrets.token_hex(16)
    failed, submit = reviewer.post(route, payload, key=key)
    failed_id = failed["task_id"]
    failure = await_value(lambda: task_ends(failed_id), 20, "calculation with a blocked source write")
    assert failure["status"] == "FAILED" and failure["failure_code"] == "CALCULATION_ERROR"
    assert failure["traceId"] == submit["traceId"]
    assert "failed with trace " + submit["traceId"] in (runtime.root / "app-restarted.log").read_text()
    counts = runtime.result_counts(failed_id)
    assert sum(counts.values()) == 0
    runtime.query("DROP TRIGGER cabin.verification_failure;")

    stop(runtime.processes[-1])
    restarted = runtime.app("app-verified.log")
    await_value(lambda: status(runtime.url + "/ready") == 200, 30, "application ready after reloading", restarted)
    replay, replay_info = reviewer.post(route, payload, key=key)
    assert replay == failed and replay_info["traceId"] == submit["traceId"]
    conflict, conflict_info = reviewer.post(route, {**payload, "period_id": "2025-03"}, (409,), key=key)
    assert conflict["code"] == "IDEMPOTENCY_CONFLICT"

    retry, retry_info = reviewer.post(route, payload)
    retry_id = retry["task_id"]
    finished = await_value(lambda: task_ends(retry_id), 20, "calculation retry after removing fault")
    retry_counts = runtime.result_counts(retry_id)
    assert retry_id != failed_id and finished["status"] == "SUCCEEDED"
    assert retry_counts == {"versions": 1, "results": 240, "sources": 240}
    audits = reviewer.get("audits", object_type="calculations", object_id=retry_id, traceId=retry_info["traceId"])
    assert {item["action"] for item in audits["items"]} == {"SUBMIT", "SUCCEED"}
    return {"failed_task_id": failed_id, "failure": failure["failure_code"], "traceId": submit["traceId"],
            "failed_commit_counts": counts, "same_key_after_restart": replay_info, "changed_payload": conflict_info,
            "retry_task_id": retry_id, "retry_traceId": retry_info["traceId"], "retry_commit_counts": retry_counts,
            "retry_audits": sorted(item["action"] for item in audits["items"])}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="cabin-recovery-", dir="/tmp") as work:
        runtime = Runtime(Path(work), args)
        try:
            runtime.database()
            initialized = cold_start(runtime)
            reviewer = Client(runtime.url).auth("sim_dept_reviewer", runtime.demo_password)
            checks = [
                compare(reviewer, "monthly_expected.csv", "period_id", "results"),
                compare(reviewer, "aggregate_expected.csv", "cycle_id", "results/aggregate"),
            ]
            assert [x["observed_rows"] for x in checks] == [2880, 720]
            assert all(x["difference_count"] == 0 for x in checks)
            initialized["baseline"] = checks
            rollback = check_rollback(runtime, reviewer)
            java = subprocess.run([args.java, "-version"], check=True, capture_output=True, text=True)
            evidence = {"environment": {"platform": f"{platform.system()} {platform.machine()}",
                                        "mysql": runtime.query("SELECT VERSION();"), "java": java.stderr.splitlines()[0]},
                        "AC-36": initialized, "AC-38": rollback}
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
            print(f"Recovery and rollback verified. Evidence: {args.output}")
        finally:
            runtime.close()


if __name__ == "__main__":
    main()
