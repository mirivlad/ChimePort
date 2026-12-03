package app

import "net/http"

// A dedicated, revocable notification-only device session. No password is stored
// on the client; the same session row is deleted by logout/password reset/disable.
const mobileSessionExpiry = "9999-12-31T23:59:59Z"

func mobileAllowed(pattern string) bool {
	switch pattern {
	case "GET /api/v1/me", "GET /api/v1/channels", "GET /api/v1/messages", "GET /api/v1/events",
		"POST /api/v1/messages/read-batch", "POST /api/v1/messages/{id}/read", "DELETE /api/v1/messages/{id}/read",
		"POST /api/v1/auth/logout", "POST /api/v1/auth/remember":
		return true
	}
	return false
}

// Existing Android installations can opt in while their bearer session is valid.
// No new secret is issued, so interrupted responses are harmless. Known browser
// sessions and cookie requests cannot upgrade. Pre-v6 bearer/cookie provenance
// was not stored: a legacy token explicitly presented as bearer is eligible.
func (a *App) rememberMobileSession(w http.ResponseWriter, r *http.Request) {
	token := bearerToken(r)
	if token == "" || r.Header.Get("Origin") != "" || r.Header.Get("Cookie") != "" {
		failure(w, 403, "bearer_required", "Native bearer session required")
		return
	}
	p, ok := a.authorize(w, r)
	if !ok {
		return
	}
	if p.sessionMode == "web" {
		failure(w, 403, "invalid_mode", "Browser sessions cannot become mobile sessions")
		return
	}
	result, err := a.Store.DB.ExecContext(r.Context(), `UPDATE sessions SET mode='mobile',expires_at=? WHERE token_hash=? AND user_id=? AND expires_at>? AND mode IN ('legacy','api','mobile') AND id NOT IN (SELECT session_id FROM webpush_subscriptions) AND EXISTS (SELECT 1 FROM users WHERE id=sessions.user_id AND disabled=0)`, mobileSessionExpiry, digest(token), p.ID, now())
	if err != nil {
		a.err(w, err)
		return
	}
	if count, _ := result.RowsAffected(); count != 1 {
		failure(w, 403, "invalid_mode", "Session cannot be remembered")
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	respond(w, 200, map[string]bool{"persistent": true})
}

func (a *App) revokeMobileSessions(w http.ResponseWriter, r *http.Request) {
	p, ok := a.authorize(w, r)
	if !ok {
		return
	}
	result, err := a.Store.DB.ExecContext(r.Context(), "DELETE FROM sessions WHERE user_id=? AND mode='mobile'", p.ID)
	if err != nil {
		a.err(w, err)
		return
	}
	count, err := result.RowsAffected()
	if err != nil {
		a.err(w, err)
		return
	}
	respond(w, 200, map[string]int64{"revoked": count})
}
