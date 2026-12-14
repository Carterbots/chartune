package main

import (
	"net/http"
	"time"

	"github.com/go-chi/chi/v5"

	"github.com/Carterbots/chartune/server/internal/geo"
)

// Walk-session ingestion and the creator spatial analytics dashboard
// (完走率 / 分支分布 / 天气触发 / 节点热力 / Echo 留存). All
// timestamps are UTC Unix milliseconds (_ms), distances meters,
// coordinates WGS-84 lat/lng.

type createWalkSessionRequest struct {
	SceneID     string `json:"scene_id"`
	StartedAtMs *int64 `json:"started_at_ms"`
}

// POST /api/v1/walk-sessions -- start a walk through a scene.
func (s *apiServer) handleCreateWalkSession(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	var req createWalkSessionRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	session, err := s.geo.CreateWalkSession(r.Context(), req.SceneID,
		claims.EffectiveUserID(), req.StartedAtMs)
	if err != nil {
		s.writeStoreError(w, err, "create walk session failed")
		return
	}
	writeJSON(w, http.StatusCreated, session)
}

type addWalkEventsRequest struct {
	Events []geo.WalkEventInput `json:"events"`
}

// POST /api/v1/walk-sessions/{sessionID}/events -- batch-report up to
// 100 events into the caller's own unfinished session.
func (s *apiServer) handleAddWalkEvents(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	var req addWalkEventsRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	accepted, err := s.geo.AddWalkEvents(r.Context(),
		chi.URLParam(r, "sessionID"), claims.EffectiveUserID(), req.Events)
	if err != nil {
		s.writeStoreError(w, err, "add walk events failed")
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{
		"session_id":   chi.URLParam(r, "sessionID"),
		"accepted":     accepted,
		"timestamp_ms": time.Now().UnixMilli(),
	})
}

type finishWalkSessionRequest struct {
	Status       string  `json:"status"` // completed | abandoned
	EndedAtMs    *int64  `json:"ended_at_ms"`
	DurationMs   *int64  `json:"duration_ms"` // derived when omitted
	DistanceM    float64 `json:"distance_m"`
	EndingNodeID string  `json:"ending_node_id"`
}

// POST /api/v1/walk-sessions/{sessionID}/finish -- close the caller's
// own started session; finishing twice conflicts (409).
func (s *apiServer) handleFinishWalkSession(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	var req finishWalkSessionRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	session, err := s.geo.FinishWalkSession(r.Context(),
		chi.URLParam(r, "sessionID"), claims.EffectiveUserID(),
		geo.FinishWalkSessionInput{
			Status:       req.Status,
			EndedAtMs:    req.EndedAtMs,
			DurationMs:   req.DurationMs,
			DistanceM:    req.DistanceM,
			EndingNodeID: req.EndingNodeID,
		})
	if err != nil {
		s.writeStoreError(w, err, "finish walk session failed")
		return
	}
	writeJSON(w, http.StatusOK, session)
}

// GET /api/v1/creator/scenes/{sceneID}/analytics?from_ms&to_ms
// Creator (or moderator/admin) dashboard for a UTC-ms window;
// defaults to the last 30 days. Empty windows return zeros and
// empty arrays.
func (s *apiServer) handleSceneAnalytics(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	fromMs, hasFrom, err := parseOptionalQueryInt(r, "from_ms")
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	toMs, hasTo, err := parseOptionalQueryInt(r, "to_ms")
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	nowMs := time.Now().UnixMilli()
	if !hasTo {
		toMs = nowMs
	}
	if !hasFrom {
		fromMs = toMs - 30*24*60*60*1000
	}
	analytics, err := s.geo.SceneAnalyticsForCreator(r.Context(),
		chi.URLParam(r, "sceneID"), claims.EffectiveUserID(),
		isModerator(claims), fromMs, toMs)
	if err != nil {
		s.writeStoreError(w, err, "scene analytics failed")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"analytics":    analytics,
		"timestamp_ms": nowMs,
	})
}
