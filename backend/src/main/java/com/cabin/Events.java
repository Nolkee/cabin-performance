package com.cabin;

import static com.cabin.Fields.*;

import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
class Events {
    static final Set<String> CATEGORIES = Set.of("SAFETY", "SERVICE", "FLIGHT_OPERATION", "FLIGHT_PERFORMANCE",
            "ATTENDANCE", "COST", "CONDUCT", "TRAINING", "CONTRIBUTION");
    private static final List<String> DETAILS = List.of("employee_id", "rule_id", "rule_version", "source_type", "occurred_on",
            "issued_on", "received_on", "flight_no", "source_no", "description");
    private final Store store;
    private final Personnel personnel;
    private final Identity identity;
    private final Clock clock;

    Events(Store store, Personnel personnel, Identity identity, Clock clock) {
        this.store = store;
        this.personnel = personnel;
        this.identity = identity;
        this.clock = clock;
    }

    static String period(Map<String, ?> value) {
        LocalDate date = date(value, "DOCUMENT".equals(str(value, "source_type")) ? "issued_on" : "received_on");
        return YearMonth.from(date).plusMonths(date.getDayOfMonth() >= 26 ? 1 : 0).toString();
    }

    static String ruleKey(Map<String, ?> rule) {
        return required(rule, "rule_id") + "|" + required(rule, "rule_version");
    }

    Object saveRule(Identity.Actor actor, Map<String, Object> input, String trace) {
        allow(actor.role("DEPT_REVIEWER"));
        String key = ruleKey(input);
        check(store.find("rules", key).isEmpty(), 409, "DUPLICATE_RULE", "规则版本已存在");
        LocalDate from = date(input, "effective_from");
        LocalDate to = date(input, "effective_to");
        check(!from.isAfter(to), 422, "INVALID_INTERVAL", "规则生效日期倒置");
        check(store.bucket("rules", str(input, "rule_id")).stream().noneMatch(rule ->
                !from.isAfter(date(rule, "effective_to")) && !to.isBefore(date(rule, "effective_from"))),
                409, "RULE_INTERVAL_OVERLAP", "规则版本有效期重叠");
        String category = required(input, "category");
        check(CATEGORIES.contains(category), 422, "INVALID_CATEGORY", "规则类别无效");
        var rule = row("rule_id", str(input, "rule_id"), "rule_version", str(input, "rule_version"),
                "category", category, "rule_name", required(input, "rule_name"), "points", decimal(money(input, "points")),
                "effective_from", from.toString(), "effective_to", to.toString());
        store.insert("rules", key, str(input, "rule_id"), rule);
        identity.audit(actor, "event", "rules", key, "CREATE", null, str(rule, "rule_version"), trace);
        return rule;
    }

    Map<String, Object> validate(Map<String, Object> input) {
        personnel.employee(required(input, "employee_id"));
        var rule = store.find("rules", ruleKey(input)).orElseThrow(() -> bad("UNKNOWN_RULE", "规则版本不存在"));
        String type = required(input, "source_type");
        check(Set.of("DOCUMENT", "NOTICE").contains(type), 422, "INVALID_SOURCE_TYPE", "来源类型无效");
        LocalDate occurred = date(input, "occurred_on");
        LocalDate received = date(input, "received_on");
        LocalDate effectiveDate = received;
        check(!occurred.isAfter(received), 422, "INVALID_DATE", "发生日不得晚于接收日");
        if (type.equals("DOCUMENT")) {
            check(!str(input, "issued_on").isBlank(), 422, "MISSING_ISSUED_DATE", "公文必须提供发文日");
            effectiveDate = date(input, "issued_on");
            check(!effectiveDate.isBefore(occurred) && !effectiveDate.isAfter(received), 422, "INVALID_DATE", "发文日必须在发生日和接收日之间");
        } else {
            check(str(input, "issued_on").isBlank(), 422, "INVALID_DATE", "通知使用接收日");
        }
        check(!effectiveDate.isBefore(date(rule, "effective_from")) && !effectiveDate.isAfter(date(rule, "effective_to")),
                422, "RULE_NOT_EFFECTIVE", "规则在计分日期无效");
        required(input, "source_no");
        required(input, "description");
        var event = row("points_snapshot", str(rule, "points"), "category", str(rule, "category"));
        for (String field : DETAILS) event.put(field, str(input, field).isEmpty() ? null : str(input, field));
        event.put("period_id", period(event));
        check(store.find("periods", str(event, "period_id")).isPresent(), 422, "UNKNOWN_PERIOD", "计分日期不在考核周期内");
        return event;
    }

    Map<String, Object> inspection(Identity.Actor actor, String id, String revision) {
        var current = store.get("events", id);
        personnel.employee(actor, str(current, "employee_id"));
        if (revision.isEmpty()) return current;
        var historical = store.get("event-revisions", revision);
        check(id.equals(str(historical, "event_id")), 404, "NOT_FOUND", "事件修订不存在");
        historical.put("version", current.get("version"));
        historical.put("effective_revision_id", current.get("effective_revision_id"));
        historical.put("pending_revision_id", current.get("pending_revision_id"));
        return historical;
    }

    Map<String, Object> create(Identity.Actor actor, Map<String, Object> input, String trace) {
        allow(actor.role("TEAM_ASSISTANT", "DEPT_REVIEWER"));
        check(List.of("status", "points_snapshot", "reviewed_by").stream().noneMatch(input::containsKey),
                422, "INVALID_FIELD", "在线事件的状态、分值及审核人由系统生成");
        var event = validate(input);
        var employee = personnel.employee(actor, str(event, "employee_id"));
        check("ACTIVE".equals(str(employee, "status")), 422, "EMPLOYEE_INACTIVE", "停用员工不能新建事件");
        String source = str(event, "source_no");
        check(store.find("event-sources", source).isEmpty(), 409, "DUPLICATE_SOURCE", "事件来源号已存在");
        String eventId = id();
        String revision = id();
        event.putAll(row("event_id", eventId, "created_by", actor.id(), "revision_id", revision, "effective_revision_id", null,
                "pending_revision_id", revision, "status", "DRAFT", "version", 0, "reviews", List.of()));
        store.insert("event-sources", source, "", row("event_id", eventId));
        persist(event);
        identity.audit(actor, "event", "events", eventId, "CREATE", null, 0, trace);
        return event;
    }

    Object write(Identity.Actor actor, String id, String action, Map<String, Object> input, String trace) {
        var current = inspection(actor, id, "");
        lock(current, input);
        int version = number(current, "version");
        String state = str(current, "status");
        if ("PUT".equals(action) || "corrections".equals(action)) {
            allow(actor.role("TEAM_ASSISTANT", "DEPT_REVIEWER"));
            boolean correction = "corrections".equals(action);
            check(correction ? "APPROVED".equals(state) : Set.of("DRAFT", "REJECTED").contains(state),
                    409, "INVALID_STATE", "事件状态不允许此变更");
            var source = correction ? Api.object(input.get("replacement")) : input;
            check(List.of("status", "points_snapshot", "reviewed_by").stream().noneMatch(source::containsKey),
                    422, "INVALID_FIELD", "在线事件的状态、分值及审核人由系统生成");
            var changed = validate(source);
            check(str(changed, "source_no").equals(str(current, "source_no")) && str(changed, "employee_id").equals(str(current, "employee_id")),
                    422, "ID_MISMATCH", "事件来源号和所属人员不可变");
            if (correction) Workflow.validateCorrection(store, input, str(current, "employee_id"), period(current));
            String revision = correction ? id() : str(current, "revision_id");
            changed.putAll(row("event_id", id, "revision_id", revision, "pending_revision_id", revision,
                    "effective_revision_id", current.get("effective_revision_id"), "version", version + 1,
                    "status", "DRAFT", "created_by", actor.id(), "reviews", List.of(),
                    "reason", correction ? required(input, "reason") : current.get("reason"),
                    "appeal_id", correction ? input.get("appeal_id") : current.get("appeal_id")));
            current = changed;
        } else {
            check(required(input, "revision_id").equals(str(current, "revision_id")), 409, "REVISION_CONFLICT", "事件修订已变化");
            if ("submit".equals(action)) {
                allow(actor.role("TEAM_ASSISTANT", "DEPT_REVIEWER"));
                check(Set.of("DRAFT", "REJECTED").contains(state), 409, "INVALID_STATE", "事件尚不可提交");
                current.put("status", "SUBMITTED");
                current.put("submitted_by", actor.id());
            } else if ("review".equals(action)) {
                allow(actor.role("TEAM_LEADER", "DEPT_REVIEWER") && !actor.id().equals(str(current, "submitted_by")));
                check("SUBMITTED".equals(state), 409, "INVALID_STATE", "事件尚未提交");
                String decision = required(input, "decision");
                check(Set.of("APPROVE", "REJECT").contains(decision), 422, "INVALID_DECISION", "审核决定无效");
                current.put("status", "APPROVE".equals(decision) ? "APPROVED" : "REJECTED");
                current.put("reviewed_by", actor.id());
                var reviews = new java.util.ArrayList<>(Api.objects(current.get("reviews")));
                reviews.add(row("reviewer_user_id", actor.id(), "submitter_user_id", current.get("submitted_by"),
                        "decision", decision, "comment", str(input, "comment"),
                        "reviewed_at", clock.instant().atZone(Cabin.ZONE).toOffsetDateTime().toString(), "traceId", trace));
                current.put("reviews", reviews);
                if ("APPROVE".equals(decision)) {
                    current.put("effective_revision_id", current.get("revision_id"));
                    current.put("pending_revision_id", null);
                    store.put("effective-events", id, period(current), effective(current));
                    Workflow.approvedCorrection(store, identity, actor, current, trace, clock);
                }
            } else {
                throw new Problem(404, "NOT_FOUND", "事件操作不存在");
            }
            current.put("version", version + 1);
        }
        persist(current);
        identity.audit(actor, "event", "events", id, action, version, version + 1, trace);
        return current;
    }

    private void persist(Map<String, Object> event) {
        store.put("events", str(event, "event_id"), period(event), event);
        store.put("event-revisions", str(event, "revision_id"), str(event, "event_id"), event);
    }

    static Map<String, Object> effective(Map<String, Object> event) {
        return row("event_id", event.get("event_id"), "employee_id", event.get("employee_id"), "points_snapshot", event.get("points_snapshot"),
                "revision_id", event.get("revision_id"), "description", event.get("description"),
                "rule_id", event.get("rule_id"), "rule_version", event.get("rule_version"), "category", event.get("category"),
                "source_no", event.get("source_no"));
    }
}
