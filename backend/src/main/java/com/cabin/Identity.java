package com.cabin;

import static com.cabin.Fields.*;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

@Service
class Identity {
    private static final int SESSION_SECONDS = 8 * 60 * 60;
    static final Set<String> ROLES = Set.of("SYSTEM_ADMIN", "TEAM_ASSISTANT", "TEAM_LEADER", "DEPT_REVIEWER", "EMPLOYEE", "AUDITOR");
    private final Store store;
    private final Clock clock;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(8);

    record Actor(String id, String role, String scope, String scopeId, String employeeId) {
        boolean role(String... roles) { return List.of(roles).contains(role); }
        boolean sees(Map<String, ?> employee) {
            return switch (scope) {
                case "ALL" -> true;
                case "TEAM" -> scopeId.equals(str(employee, "team_id"));
                case "SELF" -> employeeId.equals(str(employee, "employee_id"));
                default -> false;
            };
        }
    }

    Identity(Store store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    String passwordHash(String password) {
        check(password.length() >= 10 && password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 72, 422,
                "WEAK_PASSWORD", "初始化密码至少10个字符且最多72字节");
        return encoder.encode(password);
    }

    private Actor actor(Map<String, Object> user) {
        return new Actor(str(user, "user_id"), str(user, "role_code"), str(user, "scope_type"),
                str(user, "scope_id"), str(user, "employee_id"));
    }

    Actor authenticate(String auth) {
        check(auth != null && auth.startsWith("Bearer "), 401, "UNAUTHENTICATED", "请登录");
        var session = store.find("sessions", digest(auth.substring(7))).orElseThrow(Identity::unauthenticated);
        check(Instant.parse(str(session, "expires")).isAfter(clock.instant()), 401, "SESSION_EXPIRED", "会话已过期");
        var user = store.find("users", str(session, "user_id")).orElseThrow(Identity::unauthenticated);
        check("ACTIVE".equals(str(user, "status")), 401, "ACCOUNT_DISABLED", "账号已停用");
        return actor(user);
    }

    Map<String, Object> login(Map<String, Object> input, String trace) {
        String username = required(input, "username");
        String password = required(input, "password");
        check(password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 72, 401, "INVALID_CREDENTIALS", "账号或密码无效");
        var alias = store.find("usernames", username).orElseThrow(Identity::unauthenticated);
        var user = store.get("users", str(alias, "user_id"));
        check("ACTIVE".equals(str(user, "status")) && encoder.matches(password, str(user, "password_hash")),
                401, "INVALID_CREDENTIALS", "账号或密码无效");
        String token = id() + id();
        var actor = actor(user);
        return store.change(() -> {
            store.insert("sessions", digest(token), actor.id(), row("user_id", actor.id(), "expires", clock.instant().plusSeconds(SESSION_SECONDS).toString()));
            audit(actor, "identity", "users", actor.id(), "LOGIN", null, null, trace);
            return row("access_token", token, "token_type", "Bearer", "expires_in", SESSION_SECONDS, "user", publicUser(user));
        });
    }

    private static Problem unauthenticated() {
        return new Problem(401, "UNAUTHENTICATED", "账号、密码或会话无效");
    }

    Map<String, Object> publicUser(Map<String, Object> user) {
        user.remove("password_hash");
        return user;
    }

    Object save(Actor actor, String id, Map<String, Object> input, String trace) {
        allow(actor.role("SYSTEM_ADMIN"));
        String userId = required(input, "user_id");
        String username = required(input, "username");
        check(username.matches("[A-Za-z0-9_.-]{1,80}"), 422, "INVALID_USERNAME", "用户名无效");
        String newRole = required(input, "role_code");
        String scope = required(input, "scope_type");
        String scopeId = required(input, "scope_id");
        String employee = str(input, "employee_id");
        check(ROLES.contains(newRole), 422, "INVALID_ROLE", "角色无效");
        String requiredScope = switch (newRole) {
            case "TEAM_ASSISTANT", "TEAM_LEADER" -> "TEAM";
            case "EMPLOYEE" -> "SELF";
            default -> "ALL";
        };
        check(requiredScope.equals(scope), 422, "INVALID_SCOPE", "该角色的数据范围无效");
        if (!employee.isEmpty()) store.get("employees", employee);
        if ("TEAM".equals(scope)) check("TEAM".equals(str(store.get("organizations", scopeId), "org_type")), 422, "INVALID_SCOPE", "需要有效乘务队");
        if ("SELF".equals(scope)) check(!employee.isEmpty() && employee.equals(scopeId), 422, "INVALID_SCOPE", "本人范围必须关联员工");
        if ("ALL".equals(scope)) check("COMPANY".equals(str(store.get("organizations", scopeId), "org_type")), 422, "INVALID_SCOPE", "需要有效公司");
        var old = id.isEmpty() ? null : store.get("users", id);
        if (old != null) {
            check(id.equals(userId), 422, "ID_MISMATCH", "账号编号不匹配");
            lock(old, input);
            check(!input.containsKey("password"), 422, "INVALID_FIELD", "维护接口不接收密码");
        } else {
            check(store.find("users", userId).isEmpty(), 409, "DUPLICATE_USER", "账号编号已存在");
        }
        String existing = store.find("usernames", username).map(item -> str(item, "user_id")).orElse("");
        check(existing.isEmpty() || existing.equals(userId), 409, "DUPLICATE_USER", "用户名已存在");
        String state = old == null ? "ACTIVE" : required(input, "status");
        check(Set.of("ACTIVE", "DISABLED").contains(state), 422, "INVALID_STATUS", "账号状态无效");
        check(!userId.equals(actor.id()) || (state.equals("ACTIVE") && "SYSTEM_ADMIN".equals(newRole)),
                422, "INVALID_STATUS", "不能停用当前管理员或撤销本人的管理员角色");
        var item = row("user_id", userId, "username", username, "employee_id", employee.isEmpty() ? null : employee,
                "role_code", newRole, "scope_type", scope, "scope_id", scopeId,
                "status", state, "version", old == null ? 0 : number(old, "version") + 1,
                "password_hash", old == null ? passwordHash(required(input, "password")) : old.get("password_hash"));
        if (old != null && !username.equals(str(old, "username"))) store.delete("usernames", str(old, "username"));
        store.put("usernames", username, row("user_id", userId));
        store.put("users", userId, item);
        audit(actor, "identity", "users", userId, old == null ? "CREATE" : "UPDATE",
                old == null ? null : old.get("version"), item.get("version"), trace);
        return publicUser(item);
    }

    void audit(Actor actor, String module, String kind, String object, String action, Object before, Object after, String trace) {
        String id = id();
        store.insert("audits", id, kind, row("audit_id", id, "actor_id", actor.id(), "role_code", actor.role(),
                "service", module, "object_type", kind, "object_id", object, "action", action,
                "before_version", before, "after_version", after,
                "occurred_at", clock.instant().atZone(Cabin.ZONE).toOffsetDateTime().toString(),
                "traceId", trace, "outcome", "SUCCESS"));
    }
}
