package com.cabin;

import static com.cabin.Fields.*;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
class Workflow {
    static final Set<String> UNSETTLED = Set.of("SUBMITTED", "INVESTIGATING", "ACCEPTED", "CORRECTION_PENDING", "RECALC_PENDING");
    private final Store store;
    private final Identity identity;
    private final Personnel personnel;
    private final Performance performance;
    private final Clock clock;

    Workflow(Store store, Identity identity, Personnel personnel, Performance performance, Clock clock) {
        this.store = store;
        this.identity = identity;
        this.personnel = personnel;
        this.performance = performance;
        this.clock = clock;
    }

    Object review(Identity.Actor actor, String id, boolean finalReview, Map<String, Object> command, String trace) {
        allow(finalReview ? actor.role("DEPT_REVIEWER") : actor.role("TEAM_LEADER"));
        var version = store.get("versions", id);
        allow(performance.scopeAllows(actor, version));
        lock(version, command);
        check("monthly".equals(str(version, "kind")) && Set.of("CALCULATED", "PRE_REVIEWED").contains(str(version, "status")),
                409, "INVALID_STATE", "当前结果无法审核");
        check(!performance.stale(version), 409, "SOURCE_STALE", "计算来源已变化，重新计算后审核");
        String decision = required(command, "decision");
        check(Set.of("APPROVE", "REJECT").contains(decision), 422, "INVALID_DECISION", "审核决定无效");
        if (decision.equals("REJECT")) required(command, "comment");
        String oldStatus = str(version, "status");
        var reviews = Api.object(version.get("pre_reviews"));
        var requiredTeams = (List<?>) version.get("required_teams");
        if (finalReview) {
            allow(!actor.id().equals(str(version, "created_by")));
            check(!requiredTeams.isEmpty() && reviews.keySet().containsAll(requiredTeams), 409, "PRE_REVIEW_REQUIRED", "须完成全部所需队伍预审");
            version.put("final_review", row("actor_id", actor.id(), "decision", decision, "comment", str(command, "comment"),
                    "reviewed_at", clock.instant().atZone(Cabin.ZONE).toOffsetDateTime().toString()));
        } else {
            check(requiredTeams.contains(actor.scopeId()), 403, "FORBIDDEN", "结果未包含本队");
            if (decision.equals("APPROVE")) reviews.put(actor.scopeId(), row("actor_id", actor.id(), "comment", str(command, "comment"),
                    "reviewed_at", clock.instant().atZone(Cabin.ZONE).toOffsetDateTime().toString()));
        }
        if (decision.equals("REJECT")) {
            reviews.clear();
            version.put("status", "CALCULATED");
        } else if (finalReview) {
            version.put("status", "APPROVED");
        } else if (!requiredTeams.isEmpty() && reviews.keySet().containsAll(requiredTeams)) {
            version.put("status", "PRE_REVIEWED");
        }
        version.put("pre_reviews", reviews);
        increment(version);
        store.put("versions", id, str(version, "period_id"), version);
        identity.audit(actor, "workflow", "versions", id, (finalReview ? "FINAL_" : "PRE_") + decision,
                oldStatus, version.get("status"), trace);
        return performance.versionView(actor, version);
    }

    Map<String, Object> publish(Identity.Actor actor, Map<String, Object> command, String trace) {
        allow(actor.role("DEPT_REVIEWER"));
        String type = required(command, "scope_type");
        check(Set.of("ALL", "BASE").contains(type), 422, "INVALID_SCOPE", "公示范围须为 ALL 或 BASE");
        String scope = required(command, "scope_id");
        String month = required(command, "period_id");
        String versionId = required(command, "version_id");
        var version = store.get("versions", versionId);
        lock(version, command);
        check(month.equals(str(version, "period_id")) && type.equals(str(version, "scope_type"))
                && scope.equals(str(version, "scope_id")), 422, "INVALID_SCOPE", "公示范围须与月度版本一致");
        check(!performance.stale(version), 409, "SOURCE_STALE", "结果来源已变更，须重新计算");
        check("APPROVED".equals(str(version, "status")), 409, "FINAL_REVIEW_REQUIRED", "结果须通过终审");
        OffsetDateTime start = time(command, "start_at");
        String id = id();
        var publication = row("publication_id", id, "period_id", month, "scope_type", type, "scope_id", scope,
                "version_id", versionId, "result_version", version.get("result_version"), "status", "PUBLICIZED", "version", 0,
                "start_at", start.toString(), "end_at", start.plusHours(48).toString(), "approved_by", actor.id());
        for (var previous : store.bucket("publications", month)) {
            if (!type.equals(str(previous, "scope_type")) || !scope.equals(str(previous, "scope_id"))
                    || "SUPERSEDED".equals(str(previous, "status"))) continue;
            check(number(previous, "result_version") < number(version, "result_version"), 409, "INVALID_VERSION", "公示版本须递增");
            var pending = store.bucket("appeals", str(previous, "publication_id")).stream()
                    .filter(appeal -> UNSETTLED.contains(str(appeal, "status"))).toList();
            check(pending.stream().allMatch(appeal -> "RECALC_PENDING".equals(str(appeal, "status"))),
                    409, "OPEN_APPEALS", "旧公示有未结申诉");
            for (var appeal : pending) {
                check(!str(appeal, "correction_effective_at").isBlank()
                        && !Instant.parse(str(version, "created_at")).isBefore(Instant.parse(str(appeal, "correction_effective_at"))),
                        409, "RECALC_REQUIRED", "申诉更正后须重新核算");
                appeal.put("status", "RESOLVED");
                appeal.put("replacement_version_id", versionId);
                increment(appeal);
                store.put("appeals", str(appeal, "appeal_id"), str(previous, "publication_id"), appeal);
                identity.audit(actor, "workflow", "appeals", str(appeal, "appeal_id"), "RESOLVE", "RECALC_PENDING", "RESOLVED", trace);
            }
            previous.put("status", "SUPERSEDED");
            increment(previous);
            store.put("publications", str(previous, "publication_id"), month, previous);
            var priorVersion = store.get("versions", str(previous, "version_id"));
            priorVersion.put("status", "SUPERSEDED");
            increment(priorVersion);
            store.put("versions", str(previous, "version_id"), month, priorVersion);
        }
        store.insert("publications", id, month, publication);
        version.put("status", "PUBLICIZED");
        version.put("published_at", clock.instant().toString());
        increment(version);
        store.put("versions", versionId, month, version);
        identity.audit(actor, "workflow", "publications", id, "PUBLISH", null, versionId, trace);
        return publication;
    }

    Object finalizePublication(Identity.Actor actor, String id, Map<String, Object> command, String trace) {
        allow(actor.role("DEPT_REVIEWER"));
        var publication = store.get("publications", id);
        lock(publication, command);
        check("PUBLICIZED".equals(str(publication, "status")) && !clock.instant().isBefore(time(publication, "end_at").toInstant()),
                409, "INVALID_STATE", "公示尚未结束或状态不允许归档");
        check(store.bucket("appeals", id).stream().noneMatch(a -> UNSETTLED.contains(str(a, "status"))),
                409, "OPEN_APPEALS", "尚有未结申诉");
        publication.put("status", "FINALIZED");
        increment(publication);
        store.put("publications", id, str(publication, "period_id"), publication);
        String versionId = str(publication, "version_id");
        var version = store.get("versions", versionId);
        version.put("status", "FINALIZED");
        increment(version);
        store.put("versions", versionId, str(publication, "period_id"), version);
        identity.audit(actor, "workflow", "publications", id, "FINALIZE", "PUBLICIZED", "FINALIZED", trace);
        return publication;
    }

    boolean sees(Identity.Actor actor, Map<String, Object> publication) {
        if (!performance.scopeAllows(actor, publication)) return false;
        if (!actor.role("EMPLOYEE")) return true;
        String resultId = str(publication, "version_id") + ":" + actor.employeeId();
        return store.find("results", resultId).isPresent();
    }

    static boolean open(Instant now, OffsetDateTime start, OffsetDateTime end) {
        return !now.isBefore(start.toInstant()) && now.isBefore(end.toInstant());
    }

    Object appeal(Identity.Actor actor, String id, String action, Map<String, Object> command, String trace) {
        if (id.isEmpty()) {
            allow(actor.role("EMPLOYEE"));
            String publicationId = required(command, "publication_id");
            var publication = store.get("publications", publicationId);
            allow(sees(actor, publication));
            lock(publication, command);
            check("PUBLICIZED".equals(str(publication, "status"))
                    && open(clock.instant(), time(publication, "start_at"), time(publication, "end_at")),
                    409, "PUBLICATION_CLOSED", "当前不在可申诉时间内");
            var pending = store.bucket("appeals", publicationId).stream().filter(a -> actor.employeeId().equals(str(a, "employee_id"))
                    && UNSETTLED.contains(str(a, "status"))).findFirst();
            if (pending.isPresent()) return pending.get();
            String newId = id();
            var appeal = row("appeal_id", newId, "publication_id", publicationId, "employee_id", actor.employeeId(),
                    "reason", required(command, "reason"), "submitted_at", clock.instant().atZone(Cabin.ZONE).toOffsetDateTime().toString(),
                    "status", "SUBMITTED", "version", 0, "resolution", null);
            store.insert("appeals", newId, publicationId, appeal);
            identity.audit(actor, "workflow", "appeals", newId, "SUBMIT", null, "SUBMITTED", trace);
            return appeal;
        }
        var appeal = store.get("appeals", id);
        personnel.employee(actor, str(appeal, "employee_id"));
        lock(appeal, command);
        String old = str(appeal, "status");
        if ("investigate".equals(action)) {
            allow(actor.role("TEAM_LEADER"));
            check("SUBMITTED".equals(old), 409, "INVALID_STATE", "仅待调查申诉可调查");
            appeal.put("status", "INVESTIGATING");
            appeal.put("investigation", required(command, "comment"));
            appeal.put("investigator", actor.id());
        } else {
            allow(actor.role("DEPT_REVIEWER"));
            check("INVESTIGATING".equals(old), 409, "INVALID_STATE", "申诉须先由队负责人调查");
            String decision = required(command, "decision");
            check(Set.of("ACCEPT", "REJECT", "REJECTED", "ACCEPTED").contains(decision), 422, "INVALID_DECISION", "申诉决定无效");
            appeal.put("status", decision.startsWith("ACCEPT") ? "CORRECTION_PENDING" : "REJECTED");
            appeal.put("resolution", required(command, "reason"));
            appeal.put("decided_by", actor.id());
        }
        increment(appeal);
        store.put("appeals", id, str(appeal, "publication_id"), appeal);
        identity.audit(actor, "workflow", "appeals", id, action, old, appeal.get("status"), trace);
        return appeal;
    }

    static void validateCorrection(Store store, Map<String, Object> input, String employee, String period) {
        String appealId = str(input, "appeal_id");
        if (appealId.isEmpty()) return;
        var appeal = store.get("appeals", appealId);
        var publication = store.get("publications", str(appeal, "publication_id"));
        check("CORRECTION_PENDING".equals(str(appeal, "status")) && employee.equals(str(appeal, "employee_id"))
                && period.equals(str(publication, "period_id")), 409, "INVALID_APPEAL_LINK", "更正须匹配已成立申诉的员工及考核月");
    }

    static void approvedCorrection(Store store, Identity identity, Identity.Actor actor, Map<String, Object> revised,
                                   String trace, Clock clock) {
        String appealId = str(revised, "appeal_id");
        if (appealId.isEmpty()) return;
        var appeal = store.get("appeals", appealId);
        String previous = str(appeal, "status");
        check("CORRECTION_PENDING".equals(previous), 409, "INVALID_APPEAL_LINK", "该申诉已完成更正");
        appeal.put("status", "RECALC_PENDING");
        appeal.put("correction_effective_at", clock.instant().toString());
        increment(appeal);
        store.put("appeals", appealId, str(appeal, "publication_id"), appeal);
        identity.audit(actor, "workflow", "appeals", appealId, "CORRECTION_APPROVED", previous, "RECALC_PENDING", trace);
    }

    private static void increment(Map<String, Object> row) {
        row.put("version", number(row, "version") + 1);
    }
}
