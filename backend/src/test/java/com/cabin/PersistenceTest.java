package com.cabin;

import static com.cabin.Fields.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:cabin;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "cabin.seed-dir=../data", "cabin.demo-password=Unit-fixture-use-only",
})
class PersistenceTest {
    @Autowired Store store;
    @Autowired Api api;
    @Autowired Identity identity;
    @Autowired Personnel personnel;
    @Autowired Events events;
    @Autowired Performance performance;
    @Autowired Transfers transfers;
    @Autowired JdbcTemplate jdbc;

    @Test
    void ac05AssignmentIntervalsAreClosed() throws Exception {
        for (var item : RulesTest.fixture("assignment_cases")) {
            var assignment = row("assignment_id", "FIRST", "employee_id", "SIM-E0001", "start_at", item.get("existing_start_at"), "end_at", item.get("existing_end_at"));
            var next = row("assignment_id", "NEXT", "employee_id", "SIM-E0001", "start_at", item.get("new_start_at"), "end_at", item.get("new_end_at"),
                    "home_base_id", "BASE-01", "destination_base_id", "BASE-02", "position_code", "CREW");
            if (time(next, "start_at").isAfter(time(next, "end_at"))) {
                assertEquals("INVALID_INTERVAL", assertThrows(Problem.class, () -> personnel.validateAssignment(next)).code);
            } else {
                assertEquals("OVERLAP".equals(str(item, "expected_status")), personnel.overlaps(assignment, next));
            }
        }
    }

    @Test
    void ac08HistoricalImportErrorsDoNotMutateDatabase() throws Exception {
        int before = store.all("events").size();
        String csv = Files.readString(RulesTest.FIXTURES.resolve("invalid_events.csv"));
        var errors = transfers.offlineEventErrors(csv);
        var expected = RulesTest.fixture("invalid_events_expected");
        assertEquals(expected.size(), errors.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(str(expected.get(i), "row_number"), str(errors.get(i), "row_number"));
            assertEquals(str(expected.get(i), "expected_error"), str(errors.get(i), "code"));
        }
        assertEquals(before, store.all("events").size());
    }

    @Test
    void ac17And38CalculationWriteRollsBackAndRemainsRetryable() throws Exception {
        jdbc.execute("ALTER TABLE cabin_record ADD CONSTRAINT test_reject_sources CHECK(kind <> 'sources') NOCHECK");
        String first;
        try {
            first = schedule("2025-02");
            assertEquals("FAILED", status(first));
            assertTrue(store.find("versions", first).isEmpty());
            assertTrue(store.bucket("results", first).isEmpty());
            assertTrue(store.bucket("sources", first).isEmpty());
        } finally {
            jdbc.execute("ALTER TABLE cabin_record DROP CONSTRAINT test_reject_sources");
        }
        String second = schedule("2025-02");
        assertNotEquals(first, second);
        assertEquals("SUCCEEDED", status(second));
        assertEquals(240, store.bucket("results", second).size());
        assertEquals(240, store.bucket("sources", second).size());
    }

    @Test
    void ac36WorkerRecoversAnExpiredRunningLease() throws Exception {
        String taskId = store.change(() -> {
            var submitted = performance.submit(Performance.SEED_ACTOR, "monthly",
                    row("period_id", "2025-07", "scope_type", "ALL", "scope_id", "CO-SIM", "rule_set_version", RULE_SET), "ac36-lease");
            String id = str(submitted, "task_id");
            var task = store.get("calculations", id);
            task.putAll(row("status", "RUNNING", "attempts", 1, "lease_until", Instant.EPOCH.toString(), "claim_id", "expired"));
            store.put("calculations", id, "RUNNING", task);
            return id;
        });
        assertEquals("SUCCEEDED", status(taskId));
        assertEquals(2, number(store.get("calculations", taskId), "attempts"));
        assertEquals(240, store.bucket("results", taskId).size());
    }

    @Test
    void encodedResultIdInSourcesPathIsDecoded() throws Exception {
        String versionId = schedule("2025-03");
        assertEquals("SUCCEEDED", status(versionId));
        var session = identity.login(row("username", "sim_dept_reviewer", "password", "Unit-fixture-use-only"), "test-login");
        var request = new MockHttpServletRequest("GET", "/api/v1/results/" + versionId + "%3ASIM-E0001/sources");
        request.addHeader("Authorization", "Bearer " + str(session, "access_token"));
        request.addParameter("page_size", "100");
        var response = api.read(request);
        assertEquals(200, response.getStatusCode().value());
        var body = Api.object(response.getBody());
        assertFalse(Api.objects(body.get("items")).isEmpty());
    }

    @Test
    void inactiveEmployeeCannotCreateBusinessAndRuleCategoriesAreRestricted() {
        var reviewer = new Identity.Actor("U-REVIEW", "DEPT_REVIEWER", "ALL", "CO-SIM", "");
        var leader = new Identity.Actor("U-TEAM_LEADER-01-01", "TEAM_LEADER", "TEAM", "TEAM-01-01", "");
        // FR-05: invalid rule category rejected
        assertEquals("INVALID_CATEGORY", assertThrows(Problem.class, () -> store.change(() ->
                events.saveRule(reviewer, row("rule_id", "RULE-TEST-CAT", "rule_version", "1.0", "category", "UNKNOWN_CAT",
                        "rule_name", "非法类别测试", "points", "1.00", "effective_from", "2025-01-01", "effective_to", "2025-12-31"), "t-cat"))).code);
        // FR-02: inactive employee rejected for new assignments and events
        store.change(() -> personnel.saveEmployee(reviewer, "", row("employee_id", "SIM-E-INACT", "display_name", "停用测试员",
                "base_id", "BASE-01", "team_id", "TEAM-01-01", "qualification", "CREW", "hire_date", "2024-01-01", "status", "INACTIVE"), "t-emp"));
        assertEquals("EMPLOYEE_INACTIVE", assertThrows(Problem.class, () -> store.change(() ->
                personnel.assignment(reviewer, "", "WRITE", row("employee_id", "SIM-E-INACT", "home_base_id", "BASE-01",
                        "destination_base_id", "BASE-02", "position_code", "CREW",
                        "start_at", "2025-03-01T00:00:00+08:00", "end_at", "2025-03-05T23:59:59+08:00"), "t-asg"))).code);
        assertEquals("EMPLOYEE_INACTIVE", assertThrows(Problem.class, () -> store.change(() ->
                events.create(reviewer, row("employee_id", "SIM-E-INACT", "rule_id", "RULE-01", "rule_version", "1.0",
                        "source_type", "NOTICE", "occurred_on", "2025-03-02", "received_on", "2025-03-03",
                        "source_no", "SRC-INACT-001", "description", "停用员工测试事件"), "t-ev"))).code);
        // FR-06: event review records reviewed_at timestamp
        var created = store.change(() -> events.create(reviewer, row("employee_id", "SIM-E0001", "rule_id", "RULE-01", "rule_version", "1.0",
                "source_type", "NOTICE", "occurred_on", "2025-03-02", "received_on", "2025-03-03",
                "source_no", "SRC-REV-TIME-001", "description", "审核时间戳测试"), "t-ev-c"));
        String eventId = str(created, "event_id");
        String revId = str(created, "revision_id");
        store.change(() -> events.write(reviewer, eventId, "submit", row("expected_version", 0, "revision_id", revId), "t-ev-s"));
        var reviewed = Api.object(store.change(() -> events.write(leader, eventId, "review",
                row("expected_version", 1, "revision_id", revId, "decision", "APPROVE", "comment", "通过"), "t-ev-r")));
        var reviewList = Api.objects(reviewed.get("reviews"));
        assertEquals(1, reviewList.size());
        assertFalse(str(reviewList.get(0), "reviewed_at").isBlank());
    }

    private String schedule(String period) {
        var task = store.change(() -> performance.submit(Performance.SEED_ACTOR, "monthly",
                row("period_id", period, "scope_type", "ALL", "scope_id", "CO-SIM", "rule_set_version", RULE_SET), "ac17"));
        String id = str(task, "task_id");
        performance.execute(id);
        return id;
    }

    private String status(String task) throws Exception {
        String status = "";
        for (int check = 0; check < 100; check++) {
            status = str(performance.task(Performance.SEED_ACTOR, task), "status");
            if (List.of("FAILED", "SUCCEEDED").contains(status)) return status;
            Thread.sleep(100);
        }
        return status;
    }
}
