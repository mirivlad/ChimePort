package app

import (
	"strconv"
	"strings"
	"testing"
)

func TestReadBatchMobileOwnershipSnapshotAndRetry(t *testing.T) {
	h := setup(t)
	h.login(t, "admin", "some-super-safe-password")
	h.addUser(t, "alice")
	h.addUser(t, "bob")
	h.login(t, "alice", "super-long-password")
	h.login(t, "bob", "super-long-password")
	for _, user := range []string{"alice", "bob"} {
		ch := h.channel(t, user, "home")
		src := h.source(t, user)
		_, publisher := h.sourceToken(t, user, src, ch)
		h.tokens[user+"-publisher"] = publisher
	}
	publish := func(user string) string {
		status, result := h.req(t, "POST", "/api/v1/messages", user+"-publisher", map[string]string{"channel": "home", "title": "Test"}, nil)
		mustStatus(t, status, 201, result)
		return result["id"].(string)
	}
	one, two, foreign, later := publish("alice"), publish("alice"), publish("bob"), publish("alice")
	status, data := h.req(t, "POST", "/api/v1/auth/remember", "alice", nil, nil)
	mustStatus(t, status, 200, data)
	path := "/api/v1/messages/read-batch"
	status, data = h.req(t, "POST", path, "alice-publisher", map[string]any{"ids": []string{one}}, nil)
	mustStatus(t, status, 401, data)
	for _, invalid := range [][]string{{}, {"0"}, {one, one}, {"1 OR 1=1"}} {
		status, data = h.req(t, "POST", path, "alice", map[string]any{"ids": invalid}, nil)
		mustStatus(t, status, 400, data)
	}
	tooMany := make([]string, 201)
	status, data = h.req(t, "POST", path, "alice", map[string]any{"ids": tooMany}, nil)
	mustStatus(t, status, 400, data)
	for i := 0; i < 2; i++ {
		status, data = h.req(t, "POST", path, "alice", map[string]any{"ids": []string{one, two, foreign, "9999999"}}, nil)
		mustStatus(t, status, 200, data)
		if data["processed"] != float64(4) {
			t.Fatalf("unexpected result: %v", data)
		}
	}
	for _, user := range []string{"alice", "bob"} {
		status, data = h.req(t, "GET", "/api/v1/messages", user, nil, nil)
		mustStatus(t, status, 200, data)
		for _, raw := range data["items"].([]any) {
			item := raw.(map[string]any)
			id := item["id"].(string)
			want := id == one || id == two
			if (item["read_at"] != nil) != want || (id == later && item["read_at"] != nil) {
				t.Fatalf("unexpected read state: %v", item)
			}
		}
	}
	// A user can still mark one item unread after the bulk operation.
	status, data = h.req(t, "DELETE", "/api/v1/messages/"+one+"/read", "alice", nil, nil)
	mustStatus(t, status, 200, data)
}

func TestExternalReadBatchRecipientIsolation(t *testing.T) {
	h := setup(t)
	h.login(t, "admin", "some-super-safe-password")
	h.tokens["tms"] = createTrustedForTest(t, h, "tms")
	h.tokens["crm"] = createTrustedForTest(t, h, "crm")
	publish := func(app, recipient string) string {
		status, data := h.req(t, "POST", "/api/v1/external/messages", app, map[string]string{"recipient": recipient, "title": "Test"}, nil)
		mustStatus(t, status, 201, data)
		return data["id"].(string)
	}
	one, other, foreign, later := publish("tms", "42"), publish("tms", "43"), publish("crm", "42"), publish("tms", "42")
	h.tokens["alice"] = redeemTrustedForTest(t, h, "tms", "42")
	h.tokens["bob"] = redeemTrustedForTest(t, h, "tms", "43")
	h.tokens["crm-alice"] = redeemTrustedForTest(t, h, "crm", "42")
	path := "/api/v1/external/messages/read-batch"
	status, data := h.req(t, "POST", path, "tms", map[string]any{"ids": []string{one}}, nil)
	mustStatus(t, status, 401, data)
	status, data = h.req(t, "POST", path, "alice", map[string]any{"ids": []string{one, other, foreign}}, nil)
	mustStatus(t, status, 200, data)
	for _, user := range strings.Fields("alice bob crm-alice") {
		status, data = h.req(t, "GET", "/api/v1/external/messages", user, nil, nil)
		mustStatus(t, status, 200, data)
		for _, raw := range data["items"].([]any) {
			item := raw.(map[string]any)
			id := item["id"].(string)
			if (item["read_at"] != nil) != (id == one) || (id == later && item["read_at"] != nil) {
				t.Fatalf("unexpected external read state: %v", item)
			}
		}
	}
}

func TestReadBatchFiveHundred(t *testing.T) {
	h := setup(t)
	h.login(t, "admin", "some-super-safe-password")
	ch := h.channel(t, "admin", "home")
	src := h.source(t, "admin")
	ids := make([]string, 0, 500)
	for i := 0; i < 501; i++ {
		result, err := h.store.DB.Exec("INSERT INTO messages(channel_id,source_id,title,body,priority,created_at) VALUES(?,?,?,?,?,?)", ch, src, "Test", "", "normal", now())
		if err != nil {
			t.Fatal(err)
		}
		id, err := result.LastInsertId()
		if err != nil {
			t.Fatal(err)
		}
		if i < 500 {
			ids = append(ids, strconv.FormatInt(id, 10))
		}
	}
	for start := 0; start < len(ids); start += 200 {
		end := start + 200
		if end > len(ids) {
			end = len(ids)
		}
		status, data := h.req(t, "POST", "/api/v1/messages/read-batch", "admin", map[string]any{"ids": ids[start:end]}, nil)
		mustStatus(t, status, 200, data)
	}
	var read, total int
	if err := h.store.DB.QueryRow("SELECT COUNT(*) FROM read_states").Scan(&read); err != nil {
		t.Fatal(err)
	}
	if err := h.store.DB.QueryRow("SELECT COUNT(*) FROM messages").Scan(&total); err != nil {
		t.Fatal(err)
	}
	if read != 500 || total != 501 {
		t.Fatalf("read=%d total=%d", read, total)
	}
}
