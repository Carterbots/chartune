package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/Carterbots/chartune/server/internal/geo"
)

type echoURLStub struct {
	cdnURL    string
	signedURL string
}

func (s echoURLStub) DownloadURL(string) (string, error) {
	if s.cdnURL == "" {
		return "", errors.New("CDN unavailable")
	}
	return s.cdnURL, nil
}

func (s echoURLStub) PresignGet(ctx context.Context, _ string, _ time.Duration) (string, int64, error) {
	if deadline, ok := ctx.Deadline(); !ok || time.Until(deadline) > 2*time.Second {
		panic("unbounded playback signing")
	}
	if s.signedURL == "" {
		return "", 0, context.DeadlineExceeded
	}
	return s.signedURL, 0, nil
}

func (echoURLStub) PresignPut(context.Context, string, string, time.Duration) (string, int64, error) {
	panic("unexpected upload")
}

func TestWriteEchoMutation(t *testing.T) {
	for _, tc := range []struct {
		name       string
		status     int
		visibility string
		storage    echoURLStub
		wantURL    string
	}{
		{"create without signer", http.StatusCreated, "private", echoURLStub{cdnURL: "cdn"}, ""},
		{"update without signer", http.StatusOK, "public", echoURLStub{}, ""},
		{"public CDN", http.StatusOK, "public", echoURLStub{cdnURL: "cdn"}, "cdn"},
		{"public fallback", http.StatusOK, "public", echoURLStub{signedURL: "signed"}, "signed"},
		{"private signed only", http.StatusCreated, "private", echoURLStub{"cdn", "signed"}, "signed"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s := apiServer{storage: tc.storage, logger: slog.New(slog.NewTextHandler(io.Discard, nil))}
			echo := geo.Echo{ID: "saved", Visibility: tc.visibility, Featured: true, DownloadURL: "stale"}
			w := httptest.NewRecorder()
			r := httptest.NewRequest(http.MethodPost, "/", nil)
			s.writeEchoMutation(w, r, tc.status, echo)
			var body map[string]any
			if err := json.Unmarshal(w.Body.Bytes(), &body); err != nil {
				t.Fatal(err)
			}
			if w.Code != tc.status || body["id"] != echo.ID || body["featured"] != true {
				t.Fatalf("lost mutation result: %d %v", w.Code, body)
			}
			if url, present := body["download_url"]; present != (tc.wantURL != "") || (present && url != tc.wantURL) {
				t.Errorf("download_url = %v, present = %t; want %q", url, present, tc.wantURL)
			}
		})
	}
}
