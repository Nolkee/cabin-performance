#!/usr/bin/env python3
"""Run the course scenarios against a seeded, disposable application database."""
import argparse
import csv
import io
import json
import os
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from pathlib import Path

from verify import Client

TZ = timezone(timedelta(hours=8))


class Exercise:
    def __init__(self, url):
        password = os.environ["CABIN_DEMO_PASSWORD"]
        self.anonymous = Client(url)
        self.admin = Client(url).auth("sim_system_admin", password)
        self.reviewer = Client(url).auth("sim_dept_reviewer", password)
        self.audit = Client(url).auth("sim_auditor", password)
        self.assistant = Client(url).auth("sim_team_assistant_01_01", password)
        self.other_assistant = Client(url).auth("sim_team_assistant_02_01", password)
        self.leaders = [Client(url).auth(f"sim_team_leader_01_0{i}", password) for i in (1, 2, 3)]
        self.employee = Client(url).auth("sim_emp_0001", password)
        self.evidence = {}
        self.tag = uuid.uuid4().hex[:10]

    def mark(self, checks, **data):
        for code in checks.split():
            self.evidence[code] = data

    def approval(self, version, race=False):
        route = f"reviews/{version}/pre-review"
        current = self.reviewer.get("result-versions/" + version)
        first = {"decision": "APPROVE", "comment": "预审核算明细", "expected_version": current["version"]}
        leaders = iter(self.leaders)
        leader = next(leaders)
        if race:
            with ThreadPoolExecutor(max_workers=2) as pool:
                outcomes = list(pool.map(lambda _: leader.post(route, first, expected=(200, 409)), range(2)))
            assert sorted(info["status"] for _, info in outcomes) == [200, 409]
            self.mark("AC-27", version=version, simultaneous_approvals=[info for _, info in outcomes])
        else:
            leader.post(route, first)
        for leader in leaders:
            current = self.reviewer.get("result-versions/" + version)
            leader.post(route, {**first, "expected_version": current["version"]})
        current = self.reviewer.get("result-versions/" + version)
        return self.reviewer.post(f"reviews/{version}/final-review", {**first, "expected_version": current["version"]})

    def wait(self, client, task):
        for _ in range(180):
            result = client.get("calculations/" + task["task_id"])
            if result["status"] in {"SUCCEEDED", "FAILED"}:
                assert result["status"] == "SUCCEEDED", result
                return result
            time.sleep(.15)
        raise TimeoutError("等待核算超时")

    def submit(self, client, month, scope="BASE", scope_id="BASE-01"):
        return client.post("calculations/monthly",
            {"period_id": month, "scope_type": scope, "scope_id": scope_id, "rule_set_version": "CABIN-1.1"})[0]

    def run(self, load=False):
        _, info = self.anonymous.request("employees", expected=(401,))
        self.mark("AC-01", unauthenticated=info)
        _, cross_team = self.assistant.request("employees?team_id=TEAM-02-01", expected=(403,))
        other_result = self.reviewer.get("results", period_id="2025-03", employee_id="SIM-E0002")["items"][0]
        _, cross_self = self.employee.request(f"results/{other_result['result_id']}/sources", expected=(403,))
        _, cross_export = self.assistant.post("exports/employees", {"format": "CSV", "filters": {"team_id": "TEAM-02-01"}}, expected=(403,))
        _, cross_dashboard = self.assistant.request("dashboard?period_id=2025-03&team_id=TEAM-02-01", expected=(403,))
        self.mark("AC-02", team=cross_team, employee=cross_self, export=cross_export, statistics=cross_dashboard)
        denied, info = self.admin.post("calculations/monthly", {"period_id": "2025-03", "scope_type": "ALL",
                                     "scope_id": "CO-SIM", "rule_set_version": "CABIN-1.1"}, expected=(403,))
        self.mark("AC-03", admin_cannot_modify_performance=info, code=denied["code"])
        prior = self.admin.get("employees/SIM-E0001")
        employee_update = {key: value for key, value in prior.items() if key != "version"}
        _, duplicate = self.admin.post("employees", employee_update, expected=(409,))
        _, bad_org = self.admin.request("employees/SIM-E0001", "PUT",
                                        {**employee_update, "team_id": "TEAM-02-01", "expected_version": prior["version"]}, (422,))
        _, old_lock = self.admin.request("employees/SIM-E0001", "PUT",
                                         {**employee_update, "expected_version": prior["version"] + 1}, (409,))
        assert self.admin.get("employees/SIM-E0001") == prior
        self.mark("AC-04", duplicate=duplicate, bad_org=bad_org, stale_lock=old_lock)
        event_count = self.reviewer.get("events", page_size=1)["total"]
        seed_total = {kind: self.reviewer.get(kind, page_size=1)["total"] for kind in
                      ("employees", "organizations", "assignments", "attendance", "events", "rules", "periods")}
        assert seed_total["employees"] == 240 and seed_total["periods"] == 12
        self.mark("AC-07", current_seed_totals=seed_total, initial_event_count=event_count)
        first_payload = {
            "employee_id": "SIM-E0001", "rule_id": "RULE-01", "rule_version": "1.0", "source_type": "NOTICE",
            "occurred_on": "2025-03-24", "received_on": "2025-03-25", "flight_no": "SIM1000",
            "source_no": "VERIFY-" + self.tag, "description": "=模拟现场验证",
        }
        # One online batch contains a valid line and another line with an invalid employee.
        output = io.StringIO()
        writer = csv.DictWriter(output, fieldnames=list(first_payload))
        writer.writeheader()
        writer.writerow(first_payload)
        writer.writerow({**first_payload, "employee_id": "SIM-MISSING", "source_no": "INVALID-" + self.tag})
        batch, batch_trace = self.assistant.request({"route": "imports/events", "mode": "COMMIT"}, "POST",
                                                    output.getvalue().encode(), (422,))
        assert batch["status"] == "REJECTED" and batch["errors"][0]["row_number"] == 3
        assert self.reviewer.get("events", page_size=1)["total"] == event_count
        self.mark("AC-08", online_atomic_rejection=batch_trace, errors=batch["errors"],
                  offline_fixture="PersistenceTest.ac08HistoricalImportErrorsDoNotMutateDatabase")
        output = io.StringIO()
        writer = csv.DictWriter(output, fieldnames=list(first_payload))
        writer.writeheader()
        writer.writerow(first_payload)
        data = output.getvalue().encode()
        validator, _ = self.assistant.request({"route": "imports/events", "mode": "PREVIEW"}, "POST", data, (200,))
        assert validator["new_rows"] == 1
        commit, commit_info = self.assistant.request({"route": "imports/events", "mode": "COMMIT"}, "POST", data, (200,))
        again, repeat_info = self.assistant.request({"route": "imports/events", "mode": "COMMIT"}, "POST", data, (200,))
        cross_file, cross_info = self.assistant.request({"route": "imports/events", "mode": "COMMIT"}, "POST", b"\xef\xbb\xbf" + data, (200,))
        assert commit == again and cross_file["new_rows"] == 0
        self.mark("AC-09", first=commit_info, repeated=repeat_info, different_file=cross_info, batch=commit["batch_id"])
        event = next(row for row in self.assistant.pages("events", period_id="2025-03", employee_id="SIM-E0001")
                     if row["source_no"] == first_payload["source_no"])
        event_id = event["event_id"]
        same_version = self.reviewer.get("rules", rule_id="RULE-01")["items"][0]
        duplicate_rule, duplicate_info = self.reviewer.post("rules", same_version, expected=(409,))
        assert duplicate_rule["code"] == "DUPLICATE_RULE"
        new_rule, created_info = self.reviewer.post("rules", {**same_version, "rule_version": "VERIFY-" + self.tag,
                                                     "effective_from": "2050-01-01", "effective_to": "2050-01-02"})
        assert self.reviewer.get(f"events/{event_id}")["rule_version"] == "1.0"
        self.mark("AC-10", rejected_update=duplicate_info, new_rule=created_info, new_rule_version=new_rule["rule_version"])
        before = self.wait(self.assistant, self.submit(self.assistant, "2025-03"))
        before_version = before["version_id"]
        before_score = self.assistant.get("results", period_id="2025-03", employee_id="SIM-E0001", version_id=before_version)["items"][0]
        submitted, _ = self.assistant.post(f"events/{event_id}/submit", {"expected_version": event["version"],
                                                                         "revision_id": event["revision_id"]})
        approval = {"expected_version": submitted["version"], "revision_id": submitted["revision_id"], "decision": "APPROVE",
                    "comment": "验证奖惩审核"}
        _, denied_self = self.assistant.post(f"events/{event_id}/review", approval, expected=(403,))
        approved, audit_info = self.leaders[0].post(f"events/{event_id}/review", approval)
        assert approved["effective_revision_id"] == event["revision_id"]
        self.mark("AC-11", self_review=denied_self, team_review=audit_info)
        before_view = self.reviewer.get("result-versions/" + before_version)
        assert before_view["source_stale"]
        publish, not_published = self.reviewer.post("publications",
            {"period_id": "2025-03", "scope_type": "BASE", "scope_id": "BASE-01", "version_id": before_version,
             "expected_version": before_view["version"], "start_at": datetime.now(TZ).isoformat()}, expected=(409,))
        assert publish["code"] == "SOURCE_STALE"
        self.mark("AC-26", stale_candidate=not_published, code=publish["code"], version=before_version)
        payload = {"period_id": "2025-03", "scope_type": "TEAM", "scope_id": "TEAM-01-01", "rule_set_version": "CABIN-1.1"}
        key = str(uuid.uuid4())
        first, start_info = self.assistant.post("calculations/monthly", payload, key=key)
        same, repeat_calc = self.assistant.post("calculations/monthly", payload, key=key)
        _, different_calc = self.assistant.post("calculations/monthly", {**payload, "period_id": "2025-04"}, (409,), key=key)
        assert first == same
        self.mark("AC-16", task_id=first["task_id"], original=start_info, retry=repeat_calc, altered=different_calc)
        first_version = self.wait(self.assistant, first)["version_id"]
        first_score = self.assistant.get("results", period_id="2025-03", employee_id="SIM-E0001", version_id=first_version)["items"][0]
        delta = Decimal(first_score["event_points"]) - Decimal(before_score["event_points"])
        assert delta == Decimal("2.00")
        self.mark("AC-12", event=event_id, before=before_score["event_points"], after=first_score["event_points"], delta=str(delta))
        saved, _ = self.approval(first_version, race=True)
        pub_input = {"period_id": "2025-03", "scope_type": "BASE", "scope_id": "BASE-01", "version_id": first_version,
                     "start_at": (datetime.now(TZ) - timedelta(minutes=1)).isoformat(), "expected_version": saved["version"]}
        publish_key = str(uuid.uuid4())
        public, pub_trace = self.reviewer.post("publications", pub_input, key=publish_key)
        retry, retry_trace = self.reviewer.post("publications", pub_input, key=publish_key)
        assert retry == public
        pub_id = public["publication_id"]
        self.mark("AC-28", publication=pub_id, original=pub_trace, retry=retry_trace)
        rejected, rejection = self.reviewer.post("publications/PUB-12/finalize", {"expected_version": 0}, expected=(409,))
        assert rejected["code"] == "OPEN_APPEALS"
        self.mark("AC-32", archive_blocked=rejection, code=rejected["code"])
        appeal, appeal_trace = self.employee.post("appeals",
            {"publication_id": pub_id, "reason": "验证个人计分异议", "expected_version": public["version"]})
        appeal_id = appeal["appeal_id"]
        investigation, _ = self.leaders[0].post(f"appeals/{appeal_id}/investigate",
                                               {"comment": "核对奖惩来源，需要更正规则版本", "expected_version": appeal["version"]})
        upheld, _ = self.reviewer.post(f"appeals/{appeal_id}/decision",
                                      {"decision": "ACCEPT", "reason": "来源规则登记有误", "expected_version": investigation["version"]})
        assert upheld["status"] == "CORRECTION_PENDING"
        corrected, _ = self.assistant.post(f"events/{event_id}/corrections",
            {"appeal_id": appeal_id, "reason": "按实际规则更正", "replacement": {**first_payload, "rule_id": "RULE-05"},
             "expected_version": approved["version"]})
        assert corrected["pending_revision_id"] and corrected["effective_revision_id"] == approved["effective_revision_id"]
        correction_submitted, _ = self.assistant.post(f"events/{event_id}/submit",
            {"revision_id": corrected["revision_id"], "expected_version": corrected["version"]})
        correction_approved, correction_trace = self.leaders[0].post(f"events/{event_id}/review",
            {**approval, "revision_id": correction_submitted["revision_id"], "expected_version": correction_submitted["version"]})
        assert correction_approved["effective_revision_id"] == corrected["revision_id"]
        second_version = self.wait(self.assistant, self.submit(self.assistant, "2025-03"))["version_id"]
        second_review, _ = self.approval(second_version)
        renewed, renewed_trace = self.reviewer.post("publications", {**pub_input, "version_id": second_version,
                                                                     "expected_version": second_review["version"]})
        assert renewed["result_version"] == public["result_version"] + 1
        assert self.employee.get("appeals", publication_id=pub_id)["items"][0]["status"] == "RESOLVED"
        second_score = self.employee.get("results", period_id="2025-03", employee_id="SIM-E0001")["items"][0]
        history = self.employee.get("results", period_id="2025-03", version_id=first_version)["items"][0]
        assert second_score["version_id"] == second_version and history["total_score"] == first_score["total_score"]
        assert second_score["total_score"] != history["total_score"]
        self.mark("AC-31", old_version=first_version, old_score=history["total_score"], old_business_version=public["result_version"],
                  revised_version=second_version, revised_score=second_score["total_score"], revised_business_version=renewed["result_version"],
                  appeal=appeal_trace, approved_correction=correction_trace, republished=renewed_trace)
        appeal2, _ = self.employee.post("appeals", {"publication_id": renewed["publication_id"], "reason": "验证驳回流程",
                                                    "expected_version": renewed["version"]})
        check2, _ = self.leaders[0].post(f"appeals/{appeal2['appeal_id']}/investigate",
                                         {"comment": "已核对更正后的规则", "expected_version": appeal2["version"]})
        denied2, denied_trace = self.reviewer.post(f"appeals/{appeal2['appeal_id']}/decision",
            {"decision": "REJECT", "reason": "更正后规则与来源一致", "expected_version": check2["version"]})
        assert denied2["status"] == "REJECTED" and second_score == self.employee.get("results", period_id="2025-03")["items"][0]
        self.mark("AC-30", decision=denied_trace, unchanged_version=second_version)
        _, attendance_inf = self.assistant.post("attendance/AT-03-0001/corrections",
            {"expected_version": 0, "reason": "边界", "replacement": {"duty_days": -1, "absence_days": 0, "flight_minutes": 10, "flight_count": 1}},
            expected=(422,))
        self.mark("AC-14", invalid_attendance=attendance_inf, missing_case="RulesTest.ac15ApprovedEventsPlusFullAttendance")
        global_item = self.reviewer.get("results", period_id="2025-03", version_id=second_version, employee_id="SIM-E0001")["items"][0]
        team_item = self.assistant.get("results", period_id="2025-03", version_id=second_version, employee_id="SIM-E0001")["items"][0]
        dashboard = self.assistant.get("dashboard", period_id="2025-03", version_id=second_version)
        assert global_item["rank_no"] == team_item["rank_no"] and global_item["group_size"] == team_item["group_size"]
        export, exp_info = self.assistant.post("exports/results", {"format": "CSV",
                 "filters": {"period_id": "2025-03", "version_id": second_version, "employee_id": "SIM-E0001"}})
        csv_path = export["download_url"].removeprefix("/api/v1/")
        csv_result, down_info = self.assistant.request(csv_path)
        _, forbid_download = self.other_assistant.request(csv_path, expected=(403,))
        _, guest_download = self.anonymous.request(csv_path, expected=(401,))
        csv_rows = list(csv.DictReader(io.StringIO(csv_result.lstrip("\ufeff"))))
        assert len(csv_rows) == 1 and csv_rows[0]["version_id"] == dashboard["version_id"] == second_version
        self.mark("AC-33", version=second_version, rank=team_item["rank_no"], complete_group=team_item["group_size"], export=exp_info)
        self.mark("AC-34", downloaded=down_info, unauthorized=forbid_download, anonymous=guest_download,
                  formula_cases="RulesTest.ac34SpreadsheetFormulaCharactersAreEscaped")
        audit = list(self.audit.pages("audits", traceId=correction_trace["traceId"]))
        assert any(row["object_id"] == event_id and row["actor_id"] for row in audit)
        self.mark("AC-35", correction=correction_trace, records=audit)
        seed = self.assistant.get("assignments", employee_id="SIM-E0001")["items"]
        if seed:
            assert global_item["base_id"] == seed[0]["home_base_id"] != seed[0]["destination_base_id"]
            self.mark("AC-06", ranking_base=global_item["base_id"], assignment_destination=seed[0]["destination_base_id"])
        started = time.perf_counter()
        response, submitted = self.reviewer.post("calculations/monthly",
            {"period_id": "2025-02", "scope_type": "ALL", "scope_id": "CO-SIM", "rule_set_version": "CABIN-1.1"})
        full = self.wait(self.reviewer, response)
        elapsed_ms = (time.perf_counter() - started) * 1000
        total = self.reviewer.get("results", period_id="2025-02", version_id=full["version_id"], page_size=1)["total"]
        self.evidence["monthly_latency"] = {"duration_ms": round(elapsed_ms, 2), "limit_ms": 10000,
                                            "task": full["task_id"], "version_id": full["version_id"],
                                            "traceId": submitted["traceId"], "rows": total,
                                            "passed": elapsed_ms <= 10000 and total == 240}
        if load:
            self.bulk_import(first_payload)

    def bulk_import(self, sample):
        output = io.StringIO()
        writer = csv.DictWriter(output, fieldnames=list(sample))
        writer.writeheader()
        for index in range(10000):
            writer.writerow({**sample, "source_no": f"LOAD-{self.tag}-{index}", "description": "模拟批量导入测试"})
        result, measure = self.assistant.request({"route": "imports/events", "mode": "COMMIT"}, "POST", output.getvalue().encode(), (200,))
        assert result["status"] == "COMMITTED" and result["new_rows"] == 10000
        self.evidence["import_latency"] = {**measure, "rows": result["new_rows"], "batch": result["batch_id"],
                                            "limit_ms": 60000, "passed": measure["ms"] <= 60000}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", required=True)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--bulk", action="store_true")
    args = parser.parse_args()
    exercise = Exercise(args.url)
    try:
        exercise.run(args.bulk)
    finally:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(exercise.evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Recorded {len(exercise.evidence)} evidence entries in {args.output}")
    failed = [name for name in ("monthly_latency", "import_latency")
              if name in exercise.evidence and not exercise.evidence[name]["passed"]]
    if failed:
        print(f"Performance acceptance failed: {', '.join(failed)}", file=sys.stderr)
    return int(bool(failed))


if __name__ == "__main__":
    sys.exit(main())
