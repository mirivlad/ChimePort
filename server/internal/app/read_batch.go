package app

import (
	"net/http"
	"strings"
)

const maxReadBatch = 200

// Explicit snapshot IDs prevent a bulk operation from reading future arrivals.
// Missing or foreign IDs are indistinguishable no-ops; never disclose ownership.
func readBatchIDs(w http.ResponseWriter, r *http.Request) ([]any, bool) {
	var in struct {
		IDs []string `json:"ids"`
	}
	if !decode(w, r, &in) {
		return nil, false
	}
	if len(in.IDs) < 1 || len(in.IDs) > maxReadBatch {
		failure(w, 400, "invalid_ids", "Provide 1-200 message IDs")
		return nil, false
	}
	ids := make([]any, 0, len(in.IDs))
	seen := map[int64]bool{}
	for _, raw := range in.IDs {
		id, err := parseID(raw)
		if err != nil || seen[id] {
			failure(w, 400, "invalid_ids", "Message IDs must be positive and unique")
			return nil, false
		}
		seen[id] = true
		ids = append(ids, id)
	}
	return ids, true
}

func (a *App) markReadBatch(w http.ResponseWriter, r *http.Request) {
	p, ok := a.authorize(w, r)
	if !ok {
		return
	}
	ids, ok := readBatchIDs(w, r)
	if !ok {
		return
	}
	args := append([]any{p.ID, now(), p.ID}, ids...)
	placeholders := strings.TrimSuffix(strings.Repeat("?,", len(ids)), ",")
	_, err := a.Store.DB.ExecContext(r.Context(),
		"INSERT OR IGNORE INTO read_states(user_id,message_id,read_at) SELECT ?,m.id,? FROM messages m JOIN channels c ON c.id=m.channel_id WHERE c.owner_id=? AND m.id IN ("+placeholders+")", args...)
	if err != nil {
		a.err(w, err)
		return
	}
	respond(w, 200, map[string]any{"processed": len(ids)})
}

func (a *App) markExternalReadBatch(w http.ResponseWriter, r *http.Request) {
	s, ok := a.externalSession(w, r)
	if !ok {
		return
	}
	ids, ok := readBatchIDs(w, r)
	if !ok {
		return
	}
	args := append([]any{s.app.id, s.recipient, now(), s.app.id, s.recipient}, ids...)
	placeholders := strings.TrimSuffix(strings.Repeat("?,", len(ids)), ",")
	_, err := a.Store.DB.ExecContext(r.Context(),
		"INSERT OR IGNORE INTO external_read_states(app_id,recipient,message_id,read_at) SELECT ?,?,m.id,? FROM external_messages m WHERE m.app_id=? AND m.recipient=? AND m.id IN ("+placeholders+")", args...)
	if err != nil {
		a.err(w, err)
		return
	}
	respond(w, 200, map[string]any{"processed": len(ids)})
}
