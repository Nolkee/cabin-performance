#!/usr/bin/env python3
"""Compare the running application's initial calculations with the issue-pack baselines."""
import argparse
import csv
import json
import math
import os
import statistics
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / "data"
BASE = DATA / "02_核对基准"


def load_csv(path):
    with path.open(encoding="utf-8-sig", newline="") as stream:
        return list(csv.DictReader(stream))


class Client:
    def __init__(self, base):
        self.base = base.rstrip("/") + "/api/v1/"
        self.token = None

    def request(self, path, method="GET", input=None, expected=(200,), key=None):
        headers = {"Accept": "application/json"}
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        if method != "GET":
            headers["Idempotency-Key"] = key or str(uuid.uuid4())
        if isinstance(input, bytes):
            boundary = "cabin" + uuid.uuid4().hex
            mode = path.pop("mode")
            route = path["route"]
            headers["Content-Type"] = "multipart/form-data; boundary=" + boundary
            data = (
                f'--{boundary}\r\nContent-Disposition: form-data; name="mode"\r\n\r\n{mode}\r\n'
                f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="fixture.csv"\r\n'
                'Content-Type: text/csv\r\n\r\n'
            ).encode() + input + f"\r\n--{boundary}--\r\n".encode()
            path = route
        elif input is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(input, ensure_ascii=False).encode()
        else:
            data = None
        message = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        started = time.perf_counter()
        try:
            response = urllib.request.urlopen(message, timeout=120)
        except urllib.error.HTTPError as issue:
            response = issue
        with response:
            status = response.status
            content = response.read()
            trace = response.headers.get("X-Trace-Id")
            mime = response.headers.get("Content-Type", "")
        body = json.loads(content) if content and "application/json" in mime else content.decode()
        if status not in expected:
            raise AssertionError(f"{method} {path}: {status} {body!r}，预期 {expected}")
        return body, {"status": status, "traceId": trace, "ms": round((time.perf_counter() - started) * 1000, 2)}

    def auth(self, user, password):
        response, _ = self.request("auth/login", "POST", {"username": user, "password": password})
        self.token = response["access_token"]
        return self

    def get(self, path, **params):
        query = urllib.parse.urlencode(params)
        return self.request(path + ("?" + query if query else ""))[0]

    def post(self, path, input, expected=(200, 201, 202), key=None):
        return self.request(path, "POST", input, expected, key)

    def pages(self, path, **filters):
        offset = 1
        while True:
            page = self.get(path, page_size=100, page=offset, **filters)
            yield from page["items"]
            if offset * 100 >= page["total"]:
                return
            offset += 1


def compare(client, filename, time_field, path):
    expected = load_csv(BASE / filename)
    observed = []
    initial_versions = {}
    periods = sorted({row[time_field] for row in expected})
    for period in periods:
        historical = client.get("result-versions", **{time_field: period, "page_size": 100})
        initial = next(row for row in historical["items"] if row["result_version"] == 1 and row["scope_type"] == "ALL")
        initial_versions[period] = initial["version_id"]
        observed.extend(client.pages(path, **{time_field: period, "version_id": initial["version_id"]}))
    keyed = {(row[time_field], row["employee_id"]): row for row in observed}
    comparisons = 0
    diffs = []
    for reference in expected:
        key = reference[time_field], reference["employee_id"]
        actual = keyed.pop(key, None)
        if actual is None:
            diffs.append({"key": key, "issue": "missing_result"})
            continue
        for field, value in reference.items():
            if field == "result_id":
                continue
            comparisons += 1
            if str(actual.get(field)) != value:
                diffs.append({"key": key, "field": field, "expected": value, "actual": actual.get(field)})
    diffs.extend({"key": key, "issue": "extra_result"} for key in keyed)
    duplicates = len(observed) - len({(row[time_field], row["employee_id"]) for row in observed})
    if duplicates:
        diffs.append({"issue": "duplicate_business_key", "count": duplicates})
    return {
        "baseline": filename, "key": [time_field, "employee_id"], "periods": periods, "initial_versions": initial_versions,
        "expected_rows": len(expected), "observed_rows": len(observed), "field_comparisons": comparisons,
        "difference_count": len(diffs), "differences": diffs,
        "id_note": "result_id is a runtime identifier. The reference result_id is excluded from field comparison.",
    }


def query_load(client, concurrency, rounds):
    def query(number):
        try:
            result, info = client.request(f"results?period_id=2025-01&page={number % 10 + 1}")
            if not result["items"]:
                raise AssertionError("Performance query returned an empty page")
            return {"ok": True, **info}
        except Exception as issue:
            return {"ok": False, "error": str(issue)}
    with ThreadPoolExecutor(max_workers=concurrency) as pool:
        warmup = list(pool.map(query, range(concurrency)))
        samples = list(pool.map(query, range(concurrency * rounds)))
    values = sorted(result["ms"] for result in samples if result["ok"])
    fail = len(samples) - len(values)
    p95 = values[math.ceil(.95 * len(values)) - 1] if values else None
    limit_ms = 2000
    return {"concurrency": concurrency, "samples": len(samples), "warmup": len(warmup), "failures": fail,
            "failure_rate": fail / len(samples), "p95_ms": p95, "median_ms": statistics.median(values) if values else None,
            "p95_limit_ms": limit_ms, "passed": fail == 0 and p95 is not None and p95 <= limit_ms,
            "raw": samples}


def main():
    options = argparse.ArgumentParser()
    options.add_argument("--url", default="http://127.0.0.1:8080")
    options.add_argument("--output", type=Path, required=True)
    options.add_argument("--load", action="store_true")
    args = options.parse_args()
    client = Client(args.url).auth("sim_dept_reviewer", os.environ["CABIN_DEMO_PASSWORD"])
    report = {
        "monthly": compare(client, "monthly_expected.csv", "period_id", "results"),
        "aggregate": compare(client, "aggregate_expected.csv", "cycle_id", "results/aggregate"),
    }
    if args.load:
        report["query_load"] = query_load(client, 50, 4)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    for kind in ("monthly", "aggregate"):
        result = report[kind]
        print(f'{kind}: {result["observed_rows"]} results, {result["difference_count"]} differences')
    performance_failed = False
    if args.load:
        summary = report["query_load"]
        print(f'50 concurrent queries: P95 {summary["p95_ms"]} ms, {summary["failures"]}/{summary["samples"]} failures')
        performance_failed = not summary["passed"]
        if performance_failed:
            print("Query acceptance failed: expected no failed samples and P95 ≤ 2000 ms.", file=sys.stderr)
    return int(performance_failed or any(report[kind]["difference_count"] for kind in ("monthly", "aggregate")))


if __name__ == "__main__":
    sys.exit(main())
