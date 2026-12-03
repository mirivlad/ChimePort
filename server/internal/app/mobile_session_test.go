package app

import (
	"testing"
	"time"
)

func TestMobileSessionLifetimeScopeAndRevocation(t *testing.T) {
	h := setup(t)
	h.login(t, "admin", "some-super-safe-password")
	h.addUser(t, "alice")
	status, result := h.req(t, "POST", "/api/v1/auth/login", "", map[string]any{"username": "alice", "password": "super-long-password", "mode": "mobile"}, nil)
	mustStatus(t, status, 200, result)
	if result["persistent"] != true {
		t.Fatal("mobile session not persistent")
	}
	h.tokens["mobile"] = result["access_token"].(string)
	var expires, mode string
	if err := h.store.DB.QueryRow("SELECT expires_at,mode FROM sessions WHERE token_hash=?", digest(h.tokens["mobile"])).Scan(&expires, &mode); err != nil {
		t.Fatal(err)
	}
	if expires != mobileSessionExpiry || mode != "mobile" {
		t.Fatal("incorrect mobile session lifetime")
	}
	for _, path := range []string{"/api/v1/me", "/api/v1/channels", "/api/v1/messages"} {
		status, result = h.req(t, "GET", path, "mobile", nil, nil)
		mustStatus(t, status, 200, result)
	}
	for _, path := range []string{"/api/v1/admin/users", "/api/v1/sources", "/api/v1/webpush/subscriptions"} {
		status, result = h.req(t, "GET", path, "mobile", nil, nil)
		mustStatus(t, status, 403, result)
	}
	status, result = h.req(t, "GET", "/api/v1/me", "", nil, map[string]string{"Cookie": "chimeport_session=" + h.tokens["mobile"]})
	mustStatus(t, status, 401, result)
	status, result = h.req(t, "POST", "/api/v1/auth/logout", "mobile", nil, nil)
	mustStatus(t, status, 200, result)
	status, result = h.req(t, "GET", "/api/v1/me", "mobile", nil, nil)
	mustStatus(t, status, 401, result)
	h.login(t, "alice", "super-long-password")
	status, result = h.req(t, "POST", "/api/v1/auth/remember", "alice", nil, nil)
	mustStatus(t, status, 200, result)
	status, result = h.req(t, "POST", "/api/v1/auth/remember", "alice", nil, nil)
	mustStatus(t, status, 200, result)
	status, result = h.req(t, "GET", "/api/v1/me", "alice", nil, nil)
	mustStatus(t, status, 200, result)
	status, result = h.req(t, "POST", "/api/v1/admin/users/2/reset-password", "admin", map[string]string{"new_password": "another-long-password"}, nil)
	mustStatus(t, status, 200, result)
	status, result = h.req(t, "GET", "/api/v1/me", "alice", nil, nil)
	mustStatus(t, status, 401, result)
}

func TestRememberRejectsExpiredAndBrowserSessions(t *testing.T) {
	h := setup(t)
	h.login(t, "admin", "some-super-safe-password")
	if _, err := h.store.DB.Exec("UPDATE sessions SET expires_at=? WHERE token_hash=?", time.Now().UTC().Add(-time.Hour).Format(time.RFC3339Nano), digest(h.tokens["admin"])); err != nil {
		t.Fatal(err)
	}
	status, result := h.req(t, "POST", "/api/v1/auth/remember", "admin", nil, nil)
	mustStatus(t, status, 401, result)
	h.login(t, "admin", "some-super-safe-password")
	if _, err := h.store.DB.Exec("UPDATE sessions SET mode='web' WHERE token_hash=?", digest(h.tokens["admin"])); err != nil {
		t.Fatal(err)
	}
	status, result = h.req(t, "POST", "/api/v1/auth/remember", "admin", nil, nil)
	mustStatus(t, status, 403, result)
	status, result = h.req(t, "POST", "/api/v1/auth/remember", "", nil, map[string]string{"Cookie": "chimeport_session=" + h.tokens["admin"], "Origin": h.server.URL})
	mustStatus(t, status, 403, result)
}

func TestRemoteMobileRevocationIsOwnerScoped(t *testing.T) {
	h := setup(t)
	h.login(t, "admin", "some-super-safe-password")
	h.addUser(t, "alice")
	h.addUser(t, "bob")
	for _, user := range []string{"alice", "bob"} {
		h.login(t, user, "super-long-password")
		status, result := h.req(t, "POST", "/api/v1/auth/login", "", map[string]string{"username": user, "password": "super-long-password", "mode": "mobile"}, nil)
		mustStatus(t, status, 200, result)
		h.tokens[user+"-mobile"] = result["access_token"].(string)
	}
	status, result := h.req(t, "POST", "/api/v1/me/revoke-mobile-sessions", "alice-mobile", nil, nil)
	mustStatus(t, status, 403, result)
	status, result = h.req(t, "POST", "/api/v1/me/revoke-mobile-sessions", "alice", nil, nil)
	mustStatus(t, status, 200, result)
	if result["revoked"] != float64(1) {
		t.Fatalf("incorrect count: %v", result)
	}
	status, result = h.req(t, "GET", "/api/v1/me", "alice-mobile", nil, nil)
	mustStatus(t, status, 401, result)
	status, result = h.req(t, "GET", "/api/v1/me", "alice", nil, nil)
	mustStatus(t, status, 200, result)
	status, result = h.req(t, "GET", "/api/v1/me", "bob-mobile", nil, nil)
	mustStatus(t, status, 200, result)
}

func TestRememberMigratedLegacyBearer(t *testing.T) {
	h := setup(t)
	h.login(t, "admin", "some-super-safe-password")
	if _, err := h.store.DB.Exec("UPDATE sessions SET mode='legacy' WHERE token_hash=?", digest(h.tokens["admin"])); err != nil {
		t.Fatal(err)
	}
	status, result := h.req(t, "POST", "/api/v1/auth/remember", "admin", nil, nil)
	mustStatus(t, status, 200, result)
	// Even a user with the admin role cannot manage the server with a mobile token.
	status, result = h.req(t, "GET", "/api/v1/admin/users", "admin", nil, nil)
	mustStatus(t, status, 403, result)
	status, result = h.req(t, "GET", "/api/v1/messages", "admin", nil, nil)
	mustStatus(t, status, 200, result)
}
