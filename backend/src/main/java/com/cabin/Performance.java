package com.cabin;

import static com.cabin.Fields.*;

import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
class Performance {
    static final Identity.Actor SEED_ACTOR = new Identity.Actor("INITIALIZER", "DEPT_REVIEWER", "ALL", "CO-SIM", "");
    private static final Logger LOG = LoggerFactory.getLogger(Performance.class);
    static final long LEASE_SECONDS = 120;
    private final Store store;
    private final Personnel personnel;
    private final Identity identity;
    private final Clock clock;

    Performance(Store store, Personnel personnel, Identity identity, Clock clock) {
        this.store = store;
        this.personnel = personnel;
        this.identity = identity;
        this.clock = clock;
    }

    Map<String, Object> scope(Identity.Actor actor, Map<String, Object> input) {
        String kind = required(input, "scope_type");
        String target = required(input, "scope_id");
        check(Set.of("ALL", "BASE", "TEAM").contains(kind), 422, "INVALID_SCOPE", "核算范围无效");
        var org = store.get("organizations", target);
        String requiredType = kind.equals("ALL") ? "COMPANY" : kind;
        check(requiredType.equals(str(org, "org_type")), 422, "INVALID_SCOPE", "范围编号与类型不符");
        if ("TEAM".equals(actor.scope())) {
            var team = store.get("organizations", actor.scopeId());
            allow(kind.equals("TEAM") && target.equals(actor.scopeId())
                    || kind.equals("BASE") && target.equals(str(team, "parent_id")));
        } else {
            allow("ALL".equals(actor.scope()) && (!kind.equals("ALL") || target.equals(actor.scopeId())));
        }
        return kind.equals("TEAM") ? row("scope_type", "BASE", "scope_id", org.get("parent_id"))
                : row("scope_type", kind, "scope_id", target);
    }

    private Map<String, Object> source(String month, Map<String, Object> scope) {
        var window = store.get("periods", month);
        var people = store.all("employees").stream().filter(person -> "ACTIVE".equals(str(person, "status"))
                && !date(person, "hire_date").isAfter(date(window, "end_on"))
                && (!"BASE".equals(str(scope, "scope_type")) || str(scope, "scope_id").equals(str(person, "base_id"))))
                .map(person -> row("employee_id", person.get("employee_id"), "base_id", person.get("base_id"), "team_id", person.get("team_id"),
                        "qualification", person.get("qualification"))).toList();
        var ids = people.stream().map(person -> str(person, "employee_id")).collect(java.util.stream.Collectors.toSet());
        var attendance = store.bucket("attendance", month).stream().filter(r -> ids.contains(str(r, "employee_id")))
                .map(r -> row("attendance_id", r.get("attendance_id"), "employee_id", r.get("employee_id"),
                        "duty_days", r.get("duty_days"), "absence_days", r.get("absence_days"), "flight_minutes", r.get("flight_minutes"),
                        "flight_count", r.get("flight_count"), "revision_id", r.get("revision_id"))).toList();
        var events = store.bucket("effective-events", month).stream().filter(r -> ids.contains(str(r, "employee_id"))).toList();
        return row("period_id", month, "people", people, "attendance", attendance, "events", events);
    }

    static List<String> months(String cycle) {
        check(cycle.matches("[0-9]{4}-(H1|H2|Y)"), 422, "INVALID_CYCLE", "周期须为 YYYY-H1、YYYY-H2 或 YYYY-Y");
        int year = Integer.parseInt(cycle.substring(0, 4));
        int first = cycle.endsWith("H2") ? 7 : 1;
        int last = cycle.endsWith("H1") ? 6 : 12;
        var result = new ArrayList<String>();
        for (int month = first; month <= last; month++) result.add(YearMonth.of(year, month).toString());
        return result;
    }

    Map<String, Object> submit(Identity.Actor actor, String kind, Map<String, Object> input, String trace) {
        allow(actor.role("TEAM_ASSISTANT", "DEPT_REVIEWER"));
        var scope = scope(actor, input);
        String period = required(input, kind.equals("monthly") ? "period_id" : "cycle_id");
        var task = row("task_id", id(), "status", "PENDING", "kind", kind, "period", period,
                "scope_type", scope.get("scope_type"), "scope_id", scope.get("scope_id"),
                "actor_id", actor.id(), "role", actor.role(), "actor_scope", actor.scope(), "actor_scope_id", actor.scopeId(),
                "employee", actor.employeeId(), "attempts", 0, "traceId", trace, "created_at", clock.instant().toString());
        if (kind.equals("monthly")) {
            check(RULE_SET.equals(required(input, "rule_set_version")), 422, "INVALID_RULE_SET", "不支持该规则集");
            var snapshot = source(period, scope);
            String hash = digest(store.encode(snapshot));
            check(str(input, "expected_input_version").isBlank() || hash.equals(str(input, "expected_input_version")),
                    409, "SOURCE_STALE", "核算输入已变化");
            String snapshotId = id();
            store.insert("snapshots", snapshotId, period, snapshot);
            task.put("snapshot_id", snapshotId);
            task.put("source_hash", hash);
        } else {
            var rawIds = input.get("monthly_version_ids");
            check(rawIds instanceof List<?>, 422, "MISSING_MONTH", "需要月度版本列表");
            var list = ((List<?>) rawIds).stream().map(String::valueOf).toList();
            var required = months(period);
            check(list.size() == required.size() && new HashSet<>(list).size() == required.size(), 422, "MISSING_MONTH", "月度版本数量不符或重复");
            var byMonth = new LinkedHashMap<String, String>();
            for (String versionId : list) {
                var version = store.get("versions", versionId);
                check("monthly".equals(str(version, "kind")) && str(scope, "scope_type").equals(str(version, "scope_type"))
                        && str(scope, "scope_id").equals(str(version, "scope_id")) && !stale(version),
                        409, "INVALID_MONTH_VERSION", "月度版本范围不一致或来源已变化");
                check(byMonth.put(str(version, "period_id"), versionId) == null, 422, "MISSING_MONTH", "月份重复");
            }
            check(byMonth.keySet().containsAll(required), 422, "MISSING_MONTH", "周期缺少月份");
            task.put("monthly_version_ids", required.stream().map(byMonth::get).toList());
        }
        String taskId = str(task, "task_id");
        store.insert("calculations", taskId, "PENDING", task);
        identity.audit(actor, "performance", "calculations", taskId, "SUBMIT", null, "PENDING", trace);
        return taskView(task);
    }

    @Scheduled(fixedDelay = 250)
    void tick() {
        try {
            var pending = store.bucket("calculations", "PENDING");
            var running = store.bucket("calculations", "RUNNING");
            for (var item : running) {
                if (Instant.parse(str(item, "lease_until")).isBefore(Instant.now())) execute(str(item, "task_id"));
            }
            for (var item : pending) execute(str(item, "task_id"));
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException e) {
            LOG.warn("Calculation worker is waiting for database connectivity");
        }
    }

    void execute(String id) {
        var task = store.change(() -> {
            var saved = store.get("calculations", id);
            boolean expired = "RUNNING".equals(str(saved, "status"))
                    && Instant.parse(str(saved, "lease_until")).isBefore(Instant.now());
            if (!"PENDING".equals(str(saved, "status")) && !expired) return null;
            int attempts = number(saved, "attempts");
            if (attempts >= 3) {
                fail(saved, "RETRY_LIMIT", "核算任务重试达到上限");
                return null;
            }
            saved.putAll(row("status", "RUNNING", "attempts", attempts + 1, "lease_until", Instant.now().plusSeconds(LEASE_SECONDS).toString(),
                    "claim_id", id()));
            store.put("calculations", id, "RUNNING", saved);
            return saved;
        });
        if (task == null) return;
        try {
            var scored = score(task);
            store.change(() -> finish(task, scored));
        } catch (RuntimeException e) {
            if (!(e instanceof Problem)) LOG.error("Calculation {} failed with trace {}", id, str(task, "traceId"), e);
            store.change(() -> {
                var saved = store.get("calculations", id);
                if (!sameClaim(saved, task)) return null;
                fail(saved, e instanceof Problem problem ? problem.code : "CALCULATION_ERROR",
                        e instanceof Problem ? e.getMessage() : "核算写入失败，可重新发起");
                return null;
            });
        }
    }

    private boolean sameClaim(Map<String, Object> saved, Map<String, Object> task) {
        return "RUNNING".equals(str(saved, "status")) && str(saved, "claim_id").equals(str(task, "claim_id"));
    }

    private List<Scoring.Scored> score(Map<String, Object> task) {
        String period = str(task, "period");
        if ("monthly".equals(str(task, "kind"))) {
            var snapshot = store.get("snapshots", str(task, "snapshot_id"));
            return Scoring.monthly(period, Api.objects(snapshot.get("people")), Api.objects(snapshot.get("attendance")), Api.objects(snapshot.get("events")));
        }
        var months = ((List<?>) task.get("monthly_version_ids")).stream().map(item -> store.bucket("results", item.toString())).toList();
        return Scoring.aggregate(period, months);
    }

    private Void finish(Map<String, Object> task, List<Scoring.Scored> scored) {
        String taskId = str(task, "task_id");
        var saved = store.get("calculations", taskId);
        if (!sameClaim(saved, task)) return null;
        String period = str(task, "period");
        boolean monthly = "monthly".equals(str(task, "kind"));
        String scopeType = str(task, "scope_type");
        String scopeId = str(task, "scope_id");
        int nextVersion = store.bucket("versions", period).stream().filter(v -> scopeType.equals(str(v, "scope_type"))
                && scopeId.equals(str(v, "scope_id"))).mapToInt(v -> number(v, "result_version")).max().orElse(0) + 1;
        var members = scored.stream().map(value -> value.result().get("team_id")).distinct().sorted().toList();
        var metadata = row("version_id", taskId, "kind", task.get("kind"), "period_id", monthly ? period : null,
                "cycle_id", monthly ? null : period, "scope_type", scopeType, "scope_id", scopeId, "status", "CALCULATED",
                "created_by", task.get("actor_id"), "created_at", clock.instant().toString(), "result_version", nextVersion,
                "version", 0, "required_teams", members, "pre_reviews", row(), "snapshot_id", task.get("snapshot_id"),
                "source_hash", task.get("source_hash"), "monthly_version_ids", task.get("monthly_version_ids"));
        var rows = new LinkedHashMap<String, Map<String, Object>>();
        var lines = new LinkedHashMap<String, Map<String, Object>>();
        for (var item : scored) {
            String resultId = taskId + ":" + str(item.result(), "employee_id");
            item.result().putAll(row("result_id", resultId, "version_id", taskId, "version", nextVersion));
            rows.put(resultId, item.result());
            lines.put(resultId, row("items", item.sources()));
        }
        store.insert("versions", taskId, period, metadata);
        store.batch("results", taskId, rows);
        store.batch("sources", taskId, lines);
        saved.putAll(row("status", "SUCCEEDED", "version_id", taskId));
        store.put("calculations", taskId, "SUCCEEDED", saved);
        identity.audit(owner(task), "performance", "calculations", taskId, "SUCCEED", "RUNNING", "SUCCEEDED", str(task, "traceId"));
        return null;
    }

    private Identity.Actor owner(Map<String, Object> task) {
        return new Identity.Actor(str(task, "actor_id"), str(task, "role"), str(task, "actor_scope"), str(task, "actor_scope_id"), str(task, "employee"));
    }

    private void fail(Map<String, Object> task, String code, String message) {
        task.putAll(row("status", "FAILED", "failure_code", code, "failure_message", message));
        store.put("calculations", str(task, "task_id"), "FAILED", task);
        identity.audit(owner(task), "performance", "calculations", str(task, "task_id"), "FAIL", "RUNNING", code, str(task, "traceId"));
    }

    Map<String, Object> task(Identity.Actor actor, String id) {
        var task = store.get("calculations", id);
        allow(actor.role("DEPT_REVIEWER", "AUDITOR") || actor.id().equals(str(task, "actor_id")));
        return taskView(task);
    }

    private Map<String, Object> taskView(Map<String, Object> task) {
        return row("task_id", task.get("task_id"), "status", task.get("status"), "version_id", task.get("version_id"),
                "status_url", "/api/v1/calculations/" + str(task, "task_id"), "failure_code", task.get("failure_code"),
                "failure_message", task.get("failure_message"), "traceId", task.get("traceId"));
    }

    boolean stale(Map<String, Object> version) {
        if ("monthly".equals(str(version, "kind"))) {
            String actual = digest(store.encode(source(str(version, "period_id"), version)));
            return !actual.equals(str(version, "source_hash"));
        }
        return ((List<?>) version.get("monthly_version_ids")).stream().anyMatch(id -> stale(store.get("versions", id.toString())));
    }

    boolean formal(Map<String, Object> version) {
        if ("monthly".equals(str(version, "kind"))) {
            return Set.of("PUBLICIZED", "FINALIZED", "SUPERSEDED").contains(str(version, "status"));
        }
        return ((List<?>) version.get("monthly_version_ids")).stream().map(id -> store.get("versions", id.toString()))
                .allMatch(v -> Set.of("PUBLICIZED", "FINALIZED").contains(str(v, "status")) && !stale(v));
    }

    boolean scopeAllows(Identity.Actor actor, Map<String, Object> version) {
        if ("ALL".equals(str(version, "scope_type"))) return true;
        if ("ALL".equals(actor.scope())) return true;
        String base = "TEAM".equals(actor.scope()) ? str(store.get("organizations", actor.scopeId()), "parent_id")
                : str(personnel.employee(actor.employeeId()), "base_id");
        return base.equals(str(version, "scope_id"));
    }

    Map<String, Object> versionView(Identity.Actor actor, Map<String, Object> version) {
        allow(scopeAllows(actor, version) && (formal(version) || actor.role("TEAM_ASSISTANT", "TEAM_LEADER", "AUDITOR", "DEPT_REVIEWER")));
        boolean stale = stale(version);
        var view = new LinkedHashMap<>(version);
        view.put("formal_visible", formal(version));
        view.put("source_stale", stale);
        if (stale && !view.get("formal_visible").equals(true)) view.put("status", "STALE");
        view.remove("source_hash");
        view.remove("snapshot_id");
        if ("TEAM".equals(actor.scope())) {
            var reviews = Api.object(view.get("pre_reviews"));
            view.put("pre_reviews", reviews.containsKey(actor.scopeId()) ? row(actor.scopeId(), reviews.get(actor.scopeId())) : row());
            view.put("required_teams", List.of(actor.scopeId()));
        }
        var approvals = Api.object(view.get("pre_reviews"));
        var teams = ((List<?>) view.get("required_teams")).stream().map(String::valueOf).toList();
        view.put("pre_reviews", teams.stream().map(team -> row("team_id", team,
                "status", approvals.containsKey(team) ? "APPROVED" : "PENDING",
                "reviewed_by", approvals.containsKey(team) ? Api.object(approvals.get(team)).get("actor_id") : null)).toList());
        view.put("kind", str(version, "kind").toUpperCase(java.util.Locale.ROOT));
        return view;
    }

    Map<String, Object> resolve(Identity.Actor actor, String period, Map<String, String> filters, boolean formalOnly) {
        Api.checkFilters(actor, personnel, filters);
        String requested = filters.getOrDefault("version_id", "");
        if (!requested.isBlank()) {
            var version = store.get("versions", requested);
            check(period.equals(str(version, "period_id")) || period.equals(str(version, "cycle_id")), 422, "INVALID_VERSION", "版本与时间范围不符");
            allow(scopeAllows(actor, version) && (formal(version) || !formalOnly && actor.role("TEAM_ASSISTANT", "TEAM_LEADER", "DEPT_REVIEWER", "AUDITOR")));
            return version;
        }
        String explicitBase = filters.getOrDefault("base_id", "");
        if (explicitBase.isEmpty() && "TEAM".equals(actor.scope())) explicitBase = str(store.get("organizations", actor.scopeId()), "parent_id");
        if (explicitBase.isEmpty() && "SELF".equals(actor.scope())) explicitBase = str(personnel.employee(actor.employeeId()), "base_id");
        String base = explicitBase;
        return store.bucket("versions", period).stream().filter(version -> !str(version, "status").equals("SUPERSEDED")
                        && ("ALL".equals(str(version, "scope_type")) || base.equals(str(version, "scope_id")))
                        && scopeAllows(actor, version) && formal(version))
                .max(Comparator.comparing(version -> str(version, "published_at").isEmpty() ? str(version, "created_at") : str(version, "published_at")))
                .orElseThrow(() -> new Problem(404, "NO_PUBLISHED_RESULT", "当前周期没有可见正式结果"));
    }

    List<Map<String, Object>> results(Identity.Actor actor, Map<String, Object> version, Map<String, String> filters) {
        return store.bucket("results", str(version, "version_id")).stream().filter(actor::sees)
                .filter(result -> Api.matches(result, filters, "base_id", "team_id", "employee_id", "qualification", "group_code"))
                .sorted(Comparator.<Map<String, Object>, String>comparing(r -> str(r, "base_id"))
                        .thenComparing(r -> str(r, "group_code"))
                        .thenComparingInt(r -> r.get("rank_no") == null ? Integer.MAX_VALUE : number(r, "rank_no"))
                        .thenComparing(r -> str(r, "employee_id"))).toList();
    }

    Object sources(Identity.Actor actor, String id, Map<String, String> filters) {
        var result = store.get("results", id);
        String requested = filters.getOrDefault("version_id", str(result, "version_id"));
        check(requested.equals(str(result, "version_id")), 404, "NOT_FOUND", "结果版本不符");
        allow(actor.sees(result));
        versionView(actor, store.get("versions", requested));
        return Api.page(Api.objects(store.get("sources", id).get("items")), filters);
    }
}
