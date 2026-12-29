package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/Carterbots/chartune/server/internal/ws"
)

const (
	ugcTestPath    = "/api/v1/storage/presign-put"
	ugcTestDraftID = "f1a54f72-e829-4b33-b5ac-15d931c40640"
)

type ugcStorageStub struct {
	objectStorage
	putKey  string
	putType string
	putTTL  time.Duration
}

func (s *ugcStorageStub) PresignPut(_ context.Context, key, contentType string, ttl time.Duration) (string, int64, error) {
	s.putKey, s.putType, s.putTTL = key, contentType, ttl
	return "signed-upload", 123, nil
}

func (s *ugcStorageStub) DownloadURL(key string) (string, error) {
	return "https://cdn.example/" + key, nil
}

func TestUGCPresignRouteRequiresAuth(t *testing.T) {
	for _, tc := range []struct {
		name   string
		secret string
		status int
	}{
		{"no bearer token", "test-only", http.StatusUnauthorized},
		{"auth not configured", "", http.StatusServiceUnavailable},
	} {
		t.Run(tc.name, func(t *testing.T) {
			storage := &ugcStorageStub{}
			s := apiServer{jwtSecret: tc.secret, storage: storage}
			w := httptest.NewRecorder()
			r := httptest.NewRequest(http.MethodPost, ugcTestPath, nil)
			s.routes().ServeHTTP(w, r)
			if w.Code != tc.status || storage.putKey != "" {
				t.Fatalf("status = %d, signed key = %q; want %d and no signing", w.Code, storage.putKey, tc.status)
			}
		})
	}
}

func TestUGCPresignScopesDraftUploads(t *testing.T) {
	for _, tc := range []struct {
		name    string
		claims  ws.Claims
		draftID string
		file    string
		key     string
		status  int
	}{
		{"score uses user ID", ws.Claims{UserID: "owner-1", Subject: "account"}, ugcTestDraftID, "score.json", "ugc/owner-1/" + ugcTestDraftID + "/score.json", http.StatusOK},
		{"manifest uses subject fallback", ws.Claims{Subject: "owner-2"}, ugcTestDraftID, "manifest.json", "ugc/owner-2/" + ugcTestDraftID + "/manifest.json", http.StatusOK},
		{"invalid draft ID", ws.Claims{Subject: "owner-1"}, "not-a-uuid", "score.json", "", http.StatusBadRequest},
		{"unsupported file", ws.Claims{Subject: "owner-1"}, ugcTestDraftID, "draft.json", "", http.StatusBadRequest},
		{"invalid owner segment", ws.Claims{Subject: "invalid owner"}, ugcTestDraftID, "score.json", "", http.StatusForbidden},
	} {
		t.Run(tc.name, func(t *testing.T) {
			storage := &ugcStorageStub{}
			s := apiServer{storage: storage}
			w := httptest.NewRecorder()
			body := `{"draft_id":"` + tc.draftID + `","file_name":"` + tc.file + `"}`
			r := httptest.NewRequest(http.MethodPost, ugcTestPath, strings.NewReader(body))
			r = r.WithContext(context.WithValue(r.Context(), claimsContextKey{}, tc.claims))
			s.handlePresignPut(w, r)
			if w.Code != tc.status || storage.putKey != tc.key {
				t.Fatalf("status = %d, signed key = %q; want %d, %q", w.Code, storage.putKey, tc.status, tc.key)
			}
			if tc.status != http.StatusOK {
				return
			}
			if storage.putType != "application/json" || storage.putTTL != 15*time.Minute {
				t.Fatalf("unexpected signing options: %q, %s", storage.putType, storage.putTTL)
			}
			var ticket struct {
				ObjectKey   string `json:"object_key"`
				UploadURL   string `json:"upload_url"`
				DownloadURL string `json:"download_url"`
				ExpiresAtMs int64  `json:"expires_at_ms"`
			}
			if err := json.Unmarshal(w.Body.Bytes(), &ticket); err != nil {
				t.Fatal(err)
			}
			if ticket.ObjectKey != tc.key || ticket.UploadURL != "signed-upload" ||
				ticket.DownloadURL != "https://cdn.example/"+tc.key || ticket.ExpiresAtMs != 123 {
				t.Fatalf("unexpected upload ticket: %+v", ticket)
			}
		})
	}
}
