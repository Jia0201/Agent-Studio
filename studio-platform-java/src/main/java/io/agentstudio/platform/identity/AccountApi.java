package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static io.agentstudio.platform.transport.HttpApi.ok;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.transport.HttpApi.Result;

import java.util.*;
import java.util.concurrent.Executor;

/** Account, session and tenant endpoints. Consumer identities use their own channel handlers. */
public final class AccountApi {
    @FunctionalInterface
    public interface LoginDirectory {
        Object read(WorkspaceScope scope) throws Exception;
    }

    private final ChallengeCleanup cleanup;
    private final Accounts accounts;
    private final Tenants tenants;
    private final Set<String> origins;
    private final boolean secureCookie;
    private final AccountAssets assets;
    private final boolean loginEntryEnabled;

    public AccountApi(
            Accounts accounts,
            Set<String> origins,
            boolean secureCookie,
            AccountAssets assets,
            boolean loginEntryEnabled,
            Executor maintenance) {
        this.accounts = accounts;
        this.tenants = new Tenants(accounts.db);
        this.origins = Set.copyOf(origins);
        this.secureCookie = secureCookie;
        this.assets = assets;
        this.loginEntryEnabled = loginEntryEnabled;
        cleanup = new ChallengeCleanup(accounts.db, maintenance, System.currentTimeMillis());
    }

    public void csrf(HttpExchange x) {
        if (!Set.of("GET", "HEAD", "OPTIONS").contains(x.getRequestMethod())
                && (!origins.contains(
                                Objects.toString(x.getRequestHeaders().getFirst("Origin"), ""))
                        || !"1".equals(x.getRequestHeaders().getFirst("X-Studio-Request"))))
            throw fail(403, "CROSS_ORIGIN_DENIED");
    }

    private void cookie(HttpExchange x, String name, String value, int age) {
        x.getResponseHeaders()
                .add(
                        "Set-Cookie",
                        name
                                + "="
                                + value
                                + "; Path=/; HttpOnly; SameSite=Strict; Max-Age="
                                + age
                                + (secureCookie ? "; Secure" : ""));
    }

    public Accounts.Actor actor(HttpExchange x) throws Exception {
        Accounts.Actor a = accounts.authenticate(HttpApi.cookie(x, "studio_session"));
        if (a == null) throw fail(401, "UNAUTHENTICATED");
        return a;
    }

    /** Load optional directories only after the new session commits, using its current scope. */
    public Result session(HttpExchange x, String path, LoginDirectory directory) throws Exception {
        String method = x.getRequestMethod();
        if (path.equals("/auth/captcha") && method.equals("GET")) {
            var c =
                    accounts.captcha(
                            HttpApi.cookie(x, "studio_challenge"),
                            HttpApi.cookie(x, "studio_browser"),
                            x.getRemoteAddress().getAddress().getHostAddress());
            cleanup.onIssued(System.currentTimeMillis());
            cookie(x, "studio_challenge", c.id(), 120);
            cookie(x, "studio_browser", c.browser(), 86400);
            return ok(Map.of("challengeId", c.id(), "image", c.image(), "expiresIn", 120));
        }
        if (path.equals("/auth/login/password") && method.equals("POST")) {
            cookie(x, "studio_challenge", "", 0);
            boolean include =
                    loginEntryEnabled
                            && "1".equals(x.getRequestHeaders().getFirst("X-Studio-Resource-Entry"))
                            && directory != null;
            var login =
                    accounts.login(
                            HttpApi.body(x),
                            HttpApi.cookie(x, "studio_challenge"),
                            HttpApi.cookie(x, "studio_browser"),
                            HttpApi.cookie(x, "studio_session"),
                            x.getRemoteAddress().getAddress().getHostAddress());
            cookie(x, "studio_session", login.token(), 86400);
            var result = new LinkedHashMap<String, Object>();
            result.put("ok", true);
            result.put("actor", accounts.me(login.actor()));
            if (include) {
                try {
                    result.put("entry", directory.read(WorkspaceScope.session(login.token())));
                } catch (Exception unavailable) {
                    // Session creation already committed. A missing optional directory should not
                    // make the client submit the consumed challenge a second time.
                    org.slf4j.LoggerFactory.getLogger(AccountApi.class)
                            .warn("login_directory_unavailable");
                }
            }
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            return ok(result);
        }
        if (method.equals("GET")) {
            if (path.equals("/me") || path.equals("/me/avatar")) {
                var profile =
                        accounts.profileRow(
                                WorkspaceScope.session(HttpApi.cookie(x, "studio_session")));
                if (path.equals("/me")) return ok(Accounts.profile(profile));
                if (assets == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
                return assets.read(x, profile);
            }
        }
        return null;
    }

    public Result handle(HttpExchange x, Accounts.Actor a, String path, String[] p)
            throws Exception {
        String method = x.getRequestMethod();
        if (path.equals("/me/sessions") && method.equals("GET"))
            return ok(new AccountSecurity(accounts.db).sessions(a));
        if (p.length == 4
                && p[1].equals("me")
                && p[2].equals("sessions")
                && method.equals("DELETE"))
            return ok(new AccountSecurity(accounts.db).revoke(a, p[3]));
        var roles = new RoleAccess(accounts.db);
        if (path.equals("/me/permissions") && method.equals("GET")) return ok(roles.mine(a));
        if (path.equals("/iam/roles") && method.equals("POST"))
            return new Result(201, roles.create(a, HttpApi.body(x)));
        if (p.length >= 4 && p[1].equals("iam") && p[2].equals("roles")) {
            if (p.length == 4 && method.equals("GET")) return ok(roles.list(a, p[3]));
            if (p.length == 5 && p[4].equals("review") && method.equals("GET")) {
                x.getResponseHeaders().set("Cache-Control", "private, no-store");
                return ok(roles.review(a, p[3]));
            }
            if (p.length == 5 && method.equals("DELETE"))
                return ok(roles.change(a, p[3], p[4], null, false));
            if (p.length == 7 && p[5].equals("users") && Set.of("PUT", "DELETE").contains(method))
                return ok(roles.change(a, p[3], p[4], p[6], method.equals("PUT")));
        }
        if (path.equals("/auth/me") && method.equals("GET")) return ok(accounts.me(a));
        if (path.equals("/auth/logout") && method.equals("POST")) {
            accounts.logout(a);
            cookie(x, "studio_session", "", 0);
            return ok(Map.of("ok", true));
        }
        if (path.equals("/me/avatar")) {
            if (assets == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
            if (method.equals("POST")) return ok(assets.upload(a, AccountAssets.multipart(x)));
            if (method.equals("DELETE")) return ok(assets.delete(a));
        }
        if (path.equals("/me/profile") && method.equals("PATCH")) {
            accounts.rename(a, HttpApi.body(x));
            return ok(accounts.profile(a));
        }
        if (path.equals("/me/password") && method.equals("POST")) {
            var login = accounts.password(a, HttpApi.body(x));
            cookie(x, "studio_session", login.token(), 86400);
            return ok(Map.of("ok", true));
        }
        if (path.equals("/me/contexts") && method.equals("GET")) return ok(accounts.contexts(a));
        if (path.equals("/me/context") && method.equals("POST")) {
            var body = HttpApi.body(x);
            fields(body, "workspaceId");
            var login = accounts.switchSpace(a, required(body, "workspaceId", 64));
            cookie(x, "studio_session", login.token(), 86400);
            Object contexts = accounts.contexts(login.actor());
            JsonNode first = node(contexts).path("items");
            JsonNode selected = null;
            for (var item : first)
                if (item.path("workspaceId").asText().equals(login.actor().spaceId()))
                    selected = item;
            return ok(Map.of("context", selected, "resetClientState", true));
        }
        if (path.equals("/admin/sessions/revoke") && method.equals("POST"))
            return ok(tenants.revokeSessions(a, HttpApi.body(x)));
        if (path.equals("/admin/members") && method.equals("POST"))
            return ok(tenants.createUser(a, HttpApi.body(x)));
        if (path.equals("/platform/tenants")) {
            if (method.equals("GET")) return ok(tenants.listTenants(a));
            if (method.equals("POST"))
                return new Result(
                        201,
                        tenants.createTenant(
                                a,
                                HttpApi.body(x),
                                x.getRequestHeaders().getFirst("Idempotency-Key")));
        }
        if (p.length >= 4 && p[1].equals("tenants")) {
            String tenant = p[2];
            if (p.length == 4 && p[3].equals("workspaces")) {
                if (method.equals("GET")) return ok(tenants.spaces(a, tenant));
                if (method.equals("POST"))
                    return new Result(
                            201,
                            tenants.createSpace(
                                    a,
                                    tenant,
                                    HttpApi.body(x),
                                    x.getRequestHeaders().getFirst("Idempotency-Key")));
            }
            if (p.length == 4 && p[3].equals("members")) {
                if (method.equals("GET")) return ok(tenants.members(a, tenant, null, false));
                if (method.equals("POST"))
                    return ok(tenants.addByPhone(a, tenant, HttpApi.body(x)));
            }
            if (p.length == 5 && p[3].equals("members") && method.equals("PUT"))
                return ok(tenants.setMember(a, tenant, null, p[4], HttpApi.body(x)));
            if (p.length >= 5 && p[3].equals("workspaces")) {
                String space = p[4];
                if (p.length == 5 && method.equals("PATCH"))
                    return ok(tenants.rename(a, tenant, space, HttpApi.body(x)));
                if (p.length == 6
                        && Set.of("members", "candidates").contains(p[5])
                        && method.equals("GET"))
                    return ok(tenants.members(a, tenant, space, p[5].equals("candidates")));
                if (p.length == 7 && p[5].equals("members") && method.equals("PUT"))
                    return ok(tenants.setMember(a, tenant, space, p[6], HttpApi.body(x)));
            }
        }

        return null;
    }
}
