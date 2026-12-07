package com.cabin;

import static com.cabin.Fields.*;

import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.util.UriUtils;

@RestController
class Api {
    private final Store store;
    private final Identity identity;
    private final Personnel personnel;
    private final Events events;
    private final Performance performance;
    private final Workflow workflow;
    private final Transfers transfers;
    private final Clock clock;
    private final ApplicationAvailability availability;

    Api(Store store, Identity identity, Personnel personnel, Events events, Performance performance,
        Workflow workflow, Transfers transfers, Clock clock, ApplicationAvailability availability) {
        this.store = store;
        this.identity = identity;
        this.personnel = personnel;
        this.events = events;
        this.performance = performance;
        this.workflow = workflow;
        this.transfers = transfers;
        this.clock = clock;
        this.availability = availability;
    }

    @RequestMapping(path = {"/health", "/actuator/health/liveness"}, method = RequestMethod.GET)
    Object health() {
        return row("status", "UP");
    }

    @RequestMapping(path = {"/ready", "/actuator/health/readiness"}, method = RequestMethod.GET)
    Object ready() {
        check(availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC, 503, "INITIALIZING", "正在初始化应用");
        store.ready();
        return row("status", "UP", "database", "UP");
    }

    @RequestMapping(path = "/api/v1/**", method = RequestMethod.GET)
    ResponseEntity<?> read(HttpServletRequest request) {
        var actor = identity.authenticate(request.getHeader("Authorization"));
        var route = route(request);
        var filters = filters(request);
        Object result = switch (route.kind()) {
            case "auth" -> {
                check("me".equals(route.id()), 404, "NOT_FOUND", "接口不存在");
                yield identity.publicUser(store.get("users", actor.id()));
            }
            case "users" -> {
                allow(actor.role("SYSTEM_ADMIN"));
                yield route.id().isEmpty()
                        ? page(store.all("users").stream().map(identity::publicUser).toList(), filters)
                        : identity.publicUser(store.get("users", route.id()));
            }
            case "roles" -> {
                allow(actor.role("SYSTEM_ADMIN", "AUDITOR"));
                yield page(Identity.ROLES.stream().sorted().map(role -> row("role_code", role, "role_name", role,
                        "allowed_actions", actions(role))).toList(), filters);
            }
            case "organizations" -> page(store.all("organizations").stream().filter(r -> matches(r, filters, "parent_id", "org_type")).toList(), filters);
            case "periods" -> page(store.all("periods"), filters);
            case "employees", "assignments", "events", "attendance" -> domain(actor, route, filters);
            case "rules" -> page(store.all("rules").stream().filter(r -> matches(r, filters, "rule_id", "rule_version", "category")).toList(), filters);
            case "calculations" -> performance.task(actor, route.id());
            case "result-versions" -> route.id().isEmpty() ? listVersions(actor, filters)
                    : performance.versionView(actor, store.get("versions", route.id()));
            case "results" -> {
                if ("sources".equals(route.action())) yield performance.sources(actor, route.id(), filters);
                yield resultPage(actor, filters, "aggregate".equals(route.id()));
            }
            case "dashboard" -> dashboard(actor, filters);
            case "publications" -> page(store.all("publications").stream().filter(p -> workflow.sees(actor, p))
                    .filter(p -> matches(p, filters, "period_id", "scope_type", "scope_id", "status", "version_id")).toList(), filters);
            case "appeals" -> {
                checkFilters(actor, personnel, filters);
                yield page(personnel.visible(actor, "appeals").stream().filter(p -> matches(p, filters, "publication_id", "status")).toList(), filters);
            }
            case "audits" -> {
                allow(actor.role("AUDITOR", "SYSTEM_ADMIN", "DEPT_REVIEWER") && "ALL".equals(actor.scope()));
                yield page(store.all("audits").stream().filter(r -> matches(r, filters, "object_type", "object_id", "traceId"))
                        .sorted(java.util.Comparator.comparing((Map<String, Object> audit) -> str(audit, "occurred_at")).reversed()).toList(), filters);
            }
            case "export-tasks" -> {
                var task = transfers.exportTask(actor, route.id());
                if ("download".equals(route.action())) yield ResponseEntity.ok()
                        .header("X-Trace-Id", trace(request))
                        .header("Content-Disposition",
                                "attachment; filename=\"" + str(task, "kind") + ".csv\"")
                        .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                        .body(str(task, "csv"));
                yield transfers.taskView(task);
            }
            default -> throw new Problem(404, "NOT_FOUND", "接口不存在");
        };
        if (result instanceof ResponseEntity<?> response) return response;
        return ResponseEntity.ok().header("X-Trace-Id", trace(request)).body(result);
    }

    @RequestMapping(path = "/api/v1/imports/{kind}", method = RequestMethod.POST, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<?> upload(HttpServletRequest request) throws java.io.IOException {
        return write(request, null);
    }

    @RequestMapping(path = "/api/v1/**", method = {RequestMethod.POST, RequestMethod.PUT})
    ResponseEntity<?> write(HttpServletRequest request, @RequestBody(required = false) Map<String, Object> body) throws java.io.IOException {
        var route = route(request);
        var input = body == null ? row() : body;
        String trace = trace(request);
        if ("auth".equals(route.kind()) && "login".equals(route.id()) && "POST".equals(request.getMethod()))
            return ResponseEntity.ok().header("X-Trace-Id", trace).body(identity.login(input, trace));
        var actor = identity.authenticate(request.getHeader("Authorization"));
        boolean put = "PUT".equals(request.getMethod());
        String key = request.getHeader("Idempotency-Key");
        check(key != null && !key.isBlank() && key.length() <= 180, 422, "IDEMPOTENCY_REQUIRED", "缺少有效 Idempotency-Key");
        String storedKey = digest(actor.id() + "|" + key);
        String inlineCsv = null;
        String mode = "";
        if ("imports".equals(route.kind())) {
            check(request instanceof MultipartHttpServletRequest, 422, "INVALID_CSV", "请使用表单上传 CSV");
            var file = ((MultipartHttpServletRequest) request).getFile("file");
            check(file != null && !file.isEmpty(), 422, "INVALID_CSV", "缺少 CSV 文件");
            byte[] bytes = file.getBytes();
            try {
                inlineCsv = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            } catch (java.nio.charset.CharacterCodingException e) {
                throw bad("INVALID_ENCODING", "CSV 需使用 UTF-8");
            }
            mode = request.getParameter("mode");
        }
        final String csv = inlineCsv;
        final String importMode = mode == null ? "" : mode;
        var payload = row("method", request.getMethod(), "path", request.getRequestURI(), "input", canonical(input),
                "mode", importMode, "file", csv == null ? null : digest(csv));
        String hash = digest(store.encode(payload));
        var outcome = store.change(() -> {
            var currentActor = identity.authenticate(request.getHeader("Authorization"));
            allow(actor.equals(currentActor));
            var previous = store.find("idempotency", storedKey);
            if (previous.isPresent()) {
                check(hash.equals(str(previous.get(), "hash")), 409, "IDEMPOTENCY_CONFLICT", "同一幂等键已用于不同请求");
                return previous.get();
            }
            var output = mutate(actor, route, request, put, input, trace, importMode, csv);
            int status = status(route, put, output);
            var saved = row("hash", hash, "response", output, "status", status, "traceId", trace);
            store.insert("idempotency", storedKey, actor.id(), saved);
            return saved;
        });
        return ResponseEntity.status(number(outcome, "status")).header("X-Trace-Id", str(outcome, "traceId")).body(outcome.get("response"));
    }

    private int status(Route route, boolean put, Object output) {
        if (route.kind().equals("auth")) return 204;
        if (route.kind().equals("calculations") || route.kind().equals("exports")) return 202;
        if (route.kind().equals("imports")) return "REJECTED".equals(str(object(output), "status")) ? 422 : 200;
        if (route.kind().equals("publications") && route.id().isEmpty()) return 201;
        return route.id().isEmpty() && !put ? 201 : 200;
    }

    private Object mutate(Identity.Actor actor, Route route, HttpServletRequest request, boolean put, Map<String, Object> input,
                          String trace, String mode, String csv) {
        if (put) check(Set.of("users", "organizations", "employees", "assignments", "events").contains(route.kind())
                && !route.id().isEmpty() && route.action().isEmpty(), 404, "NOT_FOUND", "接口不存在");
        return switch (route.kind()) {
            case "auth" -> {
                check("logout".equals(route.id()), 404, "NOT_FOUND", "接口不存在");
                store.delete("sessions", digest(request.getHeader("Authorization").substring(7)));
                identity.audit(actor, "identity", "users", actor.id(), "LOGOUT", null, null, trace);
                yield null;
            }
            case "users" -> identity.save(actor, route.id(), input, trace);
            case "employees" -> personnel.saveEmployee(actor, route.id(), input, trace);
            case "organizations" -> personnel.saveOrganization(actor, route.id(), input, trace);
            case "assignments" -> personnel.assignment(actor, route.id(), route.action().isEmpty() ? "WRITE" : route.action(), input, trace);
            case "events" -> route.id().isEmpty() ? events.create(actor, input, trace)
                    : events.write(actor, route.id(), put ? "PUT" : route.action(), input, trace);
            case "rules" -> events.saveRule(actor, input, trace);
            case "attendance" -> {
                check(Set.of("corrections", "review").contains(route.action()), 404, "NOT_FOUND", "接口不存在");
                yield personnel.attendance(actor, route.id(), route.action(), input, trace);
            }
            case "calculations" -> {
                check(Set.of("monthly", "aggregate").contains(route.id()), 404, "NOT_FOUND", "接口不存在");
                yield performance.submit(actor, route.id(), input, trace);
            }
            case "reviews" -> {
                check(Set.of("pre-review", "final-review").contains(route.action()), 404, "NOT_FOUND", "接口不存在");
                yield workflow.review(actor, route.id(), "final-review".equals(route.action()), input, trace);
            }
            case "publications" -> {
                if (route.id().isEmpty()) yield workflow.publish(actor, input, trace);
                check("finalize".equals(route.action()), 404, "NOT_FOUND", "接口不存在");
                yield workflow.finalizePublication(actor, route.id(), input, trace);
            }
            case "appeals" -> {
                check(route.id().isEmpty() || Set.of("investigate", "decision").contains(route.action()), 404, "NOT_FOUND", "接口不存在");
                yield workflow.appeal(actor, route.id(), route.action(), input, trace);
            }
            case "imports" -> transfers.importCsv(actor, route.id(), mode, csv, trace);
            case "exports" -> transfers.export(actor, route.id(), input, trace);
            default -> throw new Problem(404, "NOT_FOUND", "接口不存在");
        };
    }

    private List<String> actions(String role) {
        return switch (role) {
            case "SYSTEM_ADMIN" -> List.of("USERS_WRITE", "ORGANIZATIONS_WRITE", "AUDIT_READ");
            case "TEAM_ASSISTANT" -> List.of("IMPORT", "EVENT_SUBMIT", "ASSIGNMENT_SUBMIT", "CALCULATE");
            case "TEAM_LEADER" -> List.of("EVENT_REVIEW", "ASSIGNMENT_REVIEW", "PRE_REVIEW", "INVESTIGATE");
            case "DEPT_REVIEWER" -> List.of("RULES_WRITE", "CALCULATE", "FINAL_REVIEW", "PUBLISH", "APPEAL_DECIDE");
            case "EMPLOYEE" -> List.of("SELF_RESULT_READ", "SELF_APPEAL");
            default -> List.of("AUDIT_READ", "RESULT_READ");
        };
    }

    private Object domain(Identity.Actor actor, Route route, Map<String, String> filters) {
        checkFilters(actor, personnel, filters);
        if (route.id().isEmpty()) return page(filterDomain(personnel.visible(actor, route.kind()), route.kind(), filters, store), filters);
        if ("events".equals(route.kind())) return events.inspection(actor, route.id(), filters.getOrDefault("revision_id", ""));
        var item = store.get(route.kind(), route.id());
        personnel.employee(actor, str(item, "employee_id"));
        return item;
    }

    static List<Map<String, Object>> filterDomain(List<Map<String, Object>> rows, String kind, Map<String, String> filters, Store store) {
        var employees = store.all("employees").stream().collect(java.util.stream.Collectors.toMap(r -> str(r, "employee_id"), r -> r));
        return rows.stream().filter(item -> matches(item, filters, "employee_id", "status", "period_id", "destination_base_id", "category")
                && matches(employees.getOrDefault(str(item, "employee_id"), row()), filters, "base_id", "team_id", "qualification")
                && (!"assignments".equals(kind) || overlapsDates(item, filters))).toList();
    }

    private static boolean overlapsDates(Map<String, Object> item, Map<String, String> filters) {
        String after = filters.getOrDefault("start_on", "");
        String before = filters.getOrDefault("end_on", "");
        return (after.isBlank() || !time(item, "end_at").toLocalDate().isBefore(date(row("date", after), "date")))
                && (before.isBlank() || !time(item, "start_at").toLocalDate().isAfter(date(row("date", before), "date")));
    }

    static void checkFilters(Identity.Actor actor, Personnel personnel, Map<String, String> filters) {
        String person = filters.getOrDefault("employee_id", "");
        String team = filters.getOrDefault("team_id", "");
        if (!person.isBlank()) personnel.employee(actor, person);
        if ("TEAM".equals(actor.scope()) && !team.isBlank()) allow(actor.scopeId().equals(team));
        if ("SELF".equals(actor.scope()) && !team.isBlank()) allow(team.equals(str(personnel.employee(actor.employeeId()), "team_id")));
    }

    private Object listVersions(Identity.Actor actor, Map<String, String> filters) {
        String period = filters.getOrDefault("period_id", filters.getOrDefault("cycle_id", ""));
        check(!period.isBlank(), 422, "REQUIRED", "请提供月份或周期");
        return page(store.bucket("versions", period).stream().filter(version -> performance.scopeAllows(actor, version)
                && (actor.role("TEAM_ASSISTANT", "TEAM_LEADER", "DEPT_REVIEWER", "AUDITOR") || performance.formal(version)))
                .map(version -> performance.versionView(actor, version)).toList(), filters);
    }

    private Object resultPage(Identity.Actor actor, Map<String, String> filters, boolean aggregate) {
        String period = required(filters, aggregate ? "cycle_id" : "period_id");
        var version = performance.resolve(actor, period, filters, false);
        var page = page(performance.results(actor, version, filters), filters);
        page.put("version_id", version.get("version_id"));
        return page;
    }

    private Object dashboard(Identity.Actor actor, Map<String, String> filters) {
        String period = filters.getOrDefault("period_id", filters.getOrDefault("cycle_id", ""));
        check(!period.isBlank(), 422, "REQUIRED", "请提供月份或周期");
        var version = performance.resolve(actor, period, filters, true);
        var rows = performance.results(actor, version, filters);
        var grades = row("A", 0, "B", 0, "C", 0, "D", 0, "E", 0);
        var categories = new java.util.TreeMap<String, Integer>();
        BigDecimal total = BigDecimal.ZERO;
        int participants = 0;
        var ids = rows.stream().map(r -> str(r, "employee_id")).collect(java.util.stream.Collectors.toSet());
        for (var result : rows) {
            if (result.get("total_score") == null) continue;
            participants++;
            total = total.add(money(result, "total_score"));
            String grade = str(result, "grade");
            grades.put(grade, number(grades, grade) + 1);
        }
        int pendingEvents = 0;
        int pendingAppeals = 0;
        long assignmentCount = 0;
        if (!actor.role("EMPLOYEE")) {
            Set<String> months = period.matches("[0-9]{4}-[0-9]{2}") ? Set.of(period) : Set.copyOf(Performance.months(period));
            var versionIds = "monthly".equals(str(version, "kind")) ? List.of(str(version, "version_id"))
                    : ((List<?>) version.get("monthly_version_ids")).stream().map(String::valueOf).toList();
            for (String monthVersion : versionIds) {
                var snapshot = store.get("snapshots", str(store.get("versions", monthVersion), "snapshot_id"));
                for (var event : objects(snapshot.get("events"))) {
                    if (ids.contains(str(event, "employee_id"))) categories.merge(str(event, "category"), 1, Integer::sum);
                }
            }
            for (String month : months) {
                pendingEvents += (int) store.bucket("events", month).stream().filter(event -> ids.contains(str(event, "employee_id"))
                        && "SUBMITTED".equals(str(event, "status"))).count();
                for (var publication : store.bucket("publications", month)) {
                    pendingAppeals += (int) store.bucket("appeals", str(publication, "publication_id")).stream()
                            .filter(a -> ids.contains(str(a, "employee_id")) && Workflow.UNSETTLED.contains(str(a, "status"))).count();
                }
            }
            var windows = months.stream().map(m -> store.get("periods", m)).toList();
            assignmentCount = store.all("assignments").stream().filter(a -> ids.contains(str(a, "employee_id"))
                    && "APPROVED".equals(str(a, "status")) && windows.stream().anyMatch(window ->
                    !time(a, "end_at").toLocalDate().isBefore(date(window, "start_on")) &&
                    !time(a, "start_at").toLocalDate().isAfter(date(window, "end_on"))))
                    .map(a -> str(a, "employee_id")).distinct().count();
        }
        return row("participant_count", participants, "average_score", participants == 0 ? null
                        : decimal(total.divide(BigDecimal.valueOf(participants), 2, RoundingMode.HALF_UP)),
                "grade_counts", grades, "event_category_counts", categories, "pending_events", pendingEvents, "pending_appeals", pendingAppeals,
                "assigned_employee_count", assignmentCount, "version_id", version.get("version_id"),
                "refreshed_at", clock.instant().atZone(Cabin.ZONE).toOffsetDateTime().toString());
    }

    static boolean matches(Map<String, ?> value, Map<String, String> filters, String... keys) {
        for (String key : keys) {
            String requested = filters.getOrDefault(key, "");
            if (!requested.isBlank() && !requested.equals(str(value, key))) return false;
        }
        return true;
    }

    static Map<String, Object> page(List<Map<String, Object>> all, Map<String, String> filters) {
        int page = number(row("page", filters.getOrDefault("page", "1")), "page");
        int size = number(row("page_size", filters.getOrDefault("page_size", "20")), "page_size");
        check(page >= 1 && size >= 1 && size <= 100, 422, "INVALID_PAGE", "分页参数无效");
        int start = (int) Math.min(all.size(), (page - 1L) * size);
        return row("items", all.subList(start, Math.min(start + size, all.size())), "page", page, "page_size", size, "total", all.size());
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        if (value == null) return row();
        check(value instanceof Map<?, ?>, 422, "INVALID_OBJECT", "需要 JSON 对象");
        return (Map<String, Object>) value;
    }

    static List<Map<String, Object>> objects(Object value) {
        if (value == null) return List.of();
        check(value instanceof List<?>, 422, "INVALID_LIST", "需要 JSON 列表");
        return ((List<?>) value).stream().map(Api::object).toList();
    }

    private Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            var sorted = new java.util.TreeMap<String, Object>();
            map.forEach((key, entry) -> sorted.put(key.toString(), canonical(entry)));
            return sorted;
        }
        if (value instanceof List<?> items) return items.stream().map(this::canonical).toList();
        return value;
    }

    private Map<String, String> filters(HttpServletRequest request) {
        var filters = new LinkedHashMap<String, String>();
        request.getParameterMap().forEach((key, values) -> filters.put(key, values[0]));
        return filters;
    }

    private Route route(HttpServletRequest request) {
        String path = request.getRequestURI().substring("/api/v1/".length());
        String[] segments = path.split("/");
        check(segments.length <= 3 && !segments[0].isBlank(), 404, "NOT_FOUND", "接口不存在");
        return new Route(decodeSegment(segments[0]), segments.length > 1 ? decodeSegment(segments[1]) : "",
                segments.length > 2 ? decodeSegment(segments[2]) : "");
    }

    private static String decodeSegment(String segment) {
        try {
            return UriUtils.decode(segment, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw bad("INVALID_REQUEST", "路径编码无效");
        }
    }

    private record Route(String kind, String id, String action) {}

    private String trace(HttpServletRequest request) {
        var previous = request.getAttribute("cabin.trace");
        if (previous != null) return previous.toString();
        String trace = id();
        request.setAttribute("cabin.trace", trace);
        return trace;
    }

    @ExceptionHandler(Problem.class)
    ResponseEntity<?> problem(Problem problem, HttpServletRequest request) {
        String trace = trace(request);
        return ResponseEntity.status(problem.status).header("X-Trace-Id", trace)
                .body(row("code", problem.code, "message", problem.getMessage(), "traceId", trace, "details", List.of()));
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<?> unavailable(Exception error, HttpServletRequest request) {
        return problem(new Problem(503, "DATABASE_UNAVAILABLE", "数据库操作暂不可用"), request);
    }

    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.multipart.MultipartException.class})
    ResponseEntity<?> malformed(Exception error, HttpServletRequest request) {
        return problem(bad("INVALID_REQUEST", "请求格式或大小无效"), request);
    }
}
