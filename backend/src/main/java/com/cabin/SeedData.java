package com.cabin;

import static com.cabin.Fields.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
class SeedData implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(SeedData.class);
    private final Store store;
    private final Identity identity;
    private final Personnel personnel;
    private final Performance performance;
    private final String folder;
    private final String password;
    private final boolean historical;

    SeedData(Store store, Identity identity, Personnel personnel, Performance performance,
             @Value("${cabin.seed-dir:}") String folder, @Value("${cabin.demo-password:}") String password,
             @Value("${cabin.seed-history:false}") boolean historical) {
        this.store = store;
        this.identity = identity;
        this.personnel = personnel;
        this.performance = performance;
        this.folder = folder;
        this.password = password;
        this.historical = historical;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        if (folder.isBlank()) return;
        if (store.find("metadata", "base-seeded").isEmpty()) {
            check(!password.isBlank(), 422, "PASSWORD_REQUIRED", "基础种子需从 CABIN_DEMO_PASSWORD 读取演示密码");
            Path base = Path.of(folder).resolve("01_业务数据");
            var seed = new LinkedHashMap<String, List<Map<String, Object>>>();
            for (String kind : List.of("organizations", "employees", "users", "periods", "attendance", "assignments", "rules", "events", "event_reviews"))
                seed.put(kind, load(base, kind));
            store.change(() -> {
                if (store.find("metadata", "base-seeded").isEmpty()) loadBase(seed);
                return null;
            });
            LOG.info("Loaded CABIN-1.1 business seed");
        }
        if (historical && store.find("metadata", "history-seeded").isEmpty()) {
            Path base = Path.of(folder).resolve("01_业务数据");
            var versions = new LinkedHashMap<String, String>();
            for (var period : store.all("periods")) {
                String month = str(period, "period_id");
                versions.put(month, baseline("monthly", "period_id", month, row("rule_set_version", RULE_SET)));
            }
            for (String cycle : List.of("2025-H1", "2025-H2", "2025-Y"))
                baseline("aggregate", "cycle_id", cycle, row("monthly_version_ids", Performance.months(cycle).stream().map(versions::get).toList()));
            var publications = load(base, "publications");
            var appeals = load(base, "appeals");
            store.change(() -> {
                if (store.find("metadata", "history-seeded").isEmpty()) {
                    restoreHistory(versions, publications, appeals);
                    store.put("metadata", "history-seeded", row("version", RULE_SET));
                }
                return null;
            });
            LOG.info("Created calculated monthly v1 and restored simulated publication history");
        }
    }

    private List<Map<String, Object>> load(Path path, String kind) throws IOException {
        return CsvFiles.parse(Files.readString(path.resolve(kind + ".csv"))).stream().map(CsvFiles.Line::data).toList();
    }

    private void loadBase(Map<String, List<Map<String, Object>>> seed) {
        bulk("organizations", seed.get("organizations"), "org_id");
        bulk("employees", seed.get("employees"), "employee_id");
        bulk("periods", seed.get("periods"), "period_id");
        bulk("assignments", seed.get("assignments"), "assignment_id");
        var hashes = seed.get("users").stream().collect(Collectors.toMap(user -> str(user, "user_id"), user -> identity.passwordHash(password)));
        for (var user : seed.get("users")) {
            String id = str(user, "user_id");
            user.putAll(row("version", 0, "status", "ACTIVE", "password_hash", hashes.get(id)));
            store.insert("users", id, "", user);
            store.insert("usernames", str(user, "username"), "", row("user_id", id));
        }
        for (var rule : seed.get("rules")) store.insert("rules", Events.ruleKey(rule), str(rule, "rule_id"), rule);
        for (var row : seed.get("attendance")) {
            var attendance = personnel.attendanceRow(row);
            String id = str(attendance, "attendance_id");
            String month = str(attendance, "period_id");
            String key = str(attendance, "employee_id") + "|" + month;
            store.insert("attendance", id, month, attendance);
            store.insert("attendance-keys", key, "", row("attendance_id", id));
            store.insert("attendance-revisions", str(attendance, "revision_id"), id, attendance);
        }
        var reviews = seed.get("event_reviews").stream().collect(Collectors.groupingBy(review -> str(review, "event_id")));
        var categories = seed.get("rules").stream().collect(Collectors.toMap(Events::ruleKey, rule -> str(rule, "category")));
        for (var event : seed.get("events")) {
            String id = str(event, "event_id");
            String revision = id + "-R1";
            String month = Events.period(event);
            boolean approved = "APPROVED".equals(str(event, "status"));
            var history = reviews.getOrDefault(id, List.of());
            event.putAll(row("version", 0, "period_id", month, "revision_id", revision, "category", categories.get(Events.ruleKey(event)),
                    "pending_revision_id", approved ? null : revision, "effective_revision_id", approved ? revision : null,
                    "reviews", history, "submitted_by", history.isEmpty() ? null : history.get(0).get("submitter_user_id")));
            store.insert("events", id, month, event);
            store.insert("event-revisions", revision, id, event);
            store.insert("event-sources", str(event, "source_no"), "", row("event_id", id));
            if (approved) store.insert("effective-events", id, month, Events.effective(event));
        }
        store.put("metadata", "base-seeded", row("version", RULE_SET));
    }

    private void bulk(String kind, List<Map<String, Object>> rows, String key) {
        var indexed = new LinkedHashMap<String, Map<String, Object>>();
        for (var row : rows) {
            row.put("version", 0);
            indexed.put(str(row, key), row);
        }
        store.batch(kind, "", indexed);
    }

    private String baseline(String kind, String field, String period, Map<String, Object> input) {
        String mapKey = "baseline-" + period;
        var previous = store.find("metadata", mapKey);
        if (previous.isPresent()) return str(previous.get(), "version_id");
        input.putAll(row(field, period, "scope_type", "ALL", "scope_id", "CO-SIM"));
        String taskKey = "seed-task-" + period;
        String taskId = store.change(() -> {
            var existing = store.find("metadata", taskKey);
            if (existing.isPresent()) {
                String previousId = str(existing.get(), "task_id");
                if (!"FAILED".equals(str(performance.task(Performance.SEED_ACTOR, previousId), "status"))) {
                    return previousId;
                }
            }
            var task = performance.submit(Performance.SEED_ACTOR, kind, input, "initialization-" + id());
            store.put("metadata", taskKey, row("task_id", task.get("task_id")));
            return str(task, "task_id");
        });
        // A previous process may have stopped after claiming the task. The scheduled
        // worker can reclaim it only after its original lease expires.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Performance.LEASE_SECONDS + 10);
        performance.execute(taskId);
        while (System.nanoTime() < deadline) {
            var task = performance.task(Performance.SEED_ACTOR, taskId);
            if ("SUCCEEDED".equals(str(task, "status"))) {
                store.change(() -> {
                    store.put("metadata", mapKey, row("version_id", taskId));
                    return null;
                });
                return taskId;
            }
            if ("FAILED".equals(str(task, "status"))) {
                throw new IllegalStateException("Baseline " + period + " failed: " + task.get("failure_message"));
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Baseline initialization interrupted", e);
            }
        }
        throw new IllegalStateException("Baseline " + period + " did not finish before the recovery deadline");
    }

    private void restoreHistory(Map<String, String> versions, List<Map<String, Object>> publications, List<Map<String, Object>> appeals) {
        for (var publication : publications) {
            String period = str(publication, "period_id");
            String id = versions.get(period);
            var version = store.get("versions", id);
            check(number(version, "result_version") == number(publication, "result_version"), 409, "INVALID_SEED_VERSION", "历史种子的业务序号无法映射");
            publication.putAll(row("version_id", id, "version", 0, "result_version", number(publication, "result_version")));
            store.insert("publications", str(publication, "publication_id"), period, publication);
            version.put("status", publication.get("status"));
            version.put("published_at", time(publication, "start_at").toInstant().toString());
            store.put("versions", id, period, version);
        }
        for (var appeal : appeals) {
            appeal.put("version", 0);
            if (str(appeal, "resolution").isBlank()) appeal.put("resolution", null);
            store.insert("appeals", str(appeal, "appeal_id"), str(appeal, "publication_id"), appeal);
        }
    }
}
