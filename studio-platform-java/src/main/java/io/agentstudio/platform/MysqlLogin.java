package io.agentstudio.platform;

import static io.agentstudio.platform.Jdbc.*;

final class MysqlLogin {
    private MysqlLogin() {}

    static Accounts.Login login(Jdbc db, String dummyHash, String phone, String password,
                                String challenge, String answer, String cookie, String browser,
                                String oldToken, String ip) throws Exception {
        return login(db,dummyHash,phone,password,challenge,answer,cookie,browser,oldToken,ip,false);
    }
    static Accounts.Login login(Jdbc db, String dummyHash, String phone, String password,
                                String challenge, String answer, String cookie, String browser,
                                String oldToken, String ip, boolean includeDirectory) throws Exception {
        return db.read(connection -> {
            var admission = one(connection, "CALL studio_v2_login_admit_v1(?,?,?,?,?,?,?,?)",
                    Passwords.digest("login-ip:" + ip), Passwords.digest("login-phone:" + phone),
                    System.currentTimeMillis() / 60000, challenge,
                    Passwords.digest(browser == null ? "" : browser), Passwords.digest(challenge + ":" + answer),
                    challenge.equals(cookie), phone);
            String outcome = text(admission, "outcome");
            if ("RATE_LIMITED".equals(outcome)) throw fail(429, outcome);
            if (!"ADMITTED".equals(outcome) || number(admission, "expires_at") < System.currentTimeMillis())
                throw fail(400, "CAPTCHA_INVALID");

            String user = text(admission, "id");
            String expected = user.isEmpty() ? dummyHash : text(admission, "password_hash");
            if (!Passwords.verify(expected, password) || user.isEmpty() || yes(admission, "disabled"))
                throw fail(401, "LOGIN_FAILED");

            String token = Passwords.token();
            String hash = Passwords.digest(token);
            String procedure = includeDirectory ? "studio_v2_login_finish_entry_v1" : "studio_v2_login_finish_v1";
            java.util.Map<String,Object> session = null;
            java.util.List<java.util.Map<String,Object>> directory = java.util.List.of();
            try (var call = statement(connection, "CALL " + procedure + "(?,?,?,?,?)", user, expected,
                    hash, oldToken == null ? null : Passwords.digest(oldToken), System.currentTimeMillis())) {
                boolean hasRows = call.execute();
                while (hasRows || call.getUpdateCount() != -1) {
                    if (hasRows) try (var result = call.getResultSet()) {
                        var batch = rows(result);
                        if (!batch.isEmpty() && batch.get(0).containsKey("outcome")) session = batch.get(0);
                        else if (!batch.isEmpty() && batch.get(0).containsKey("user_id")) directory = batch;
                    }
                    hasRows = call.getMoreResults();
                }
            }
            outcome = text(session, "outcome");
            if ("NO_WORKSPACE_ACCESS".equals(outcome)) throw fail(403, outcome);
            if (!"OK".equals(outcome)) throw fail(401, "LOGIN_FAILED");
            return new Accounts.Login(token, Accounts.actor(session, hash),directory);
        });
    }
}
