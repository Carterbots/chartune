package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/go-chi/chi/v5"

	"github.com/Carterbots/chartune/server/internal/geo"
)

// Echo endpoints. Uploads go straight to object storage with a
// presigned PUT (audio never transits this server); downloads use the
// CDN for public Echoes and presigned GETs for private ones.
// Coordinates are WGS-84 lat/lng, timestamps UTC ms, radius meters.

const echoPresignTTL = 15 * time.Minute

type echoUploadURLRequest struct {
	SceneID     string `json:"scene_id"`
	Extension   string `json:"extension"`    // ogg | wav (default ogg)
	ContentType string `json:"content_type"` // optional; derived when empty
}

// POST /api/v1/echoes/upload-url
// Issues a presigned PUT under echoes/{scene_id}/{user_id}/ so the
// later registration can verify object-key ownership by prefix.
func (s *apiServer) handleEchoUploadURL(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	var req echoUploadURLRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if _, err := s.geo.SceneCreator(r.Context(), req.SceneID); err != nil {
		s.writeStoreError(w, err, "echo upload-url failed")
		return
	}
	extension := req.Extension
	if extension == "" {
		switch strings.ToLower(strings.TrimSpace(req.ContentType)) {
		case "audio/wav", "audio/x-wav", "audio/wave":
			extension = "wav"
		default:
			extension = "ogg"
		}
	}
	extension, err := geo.ValidateEchoExtension(extension)
	if err != nil {
		s.writeStoreError(w, err, "echo upload-url failed")
		return
	}
	contentType := strings.TrimSpace(req.ContentType)
	if contentType == "" {
		contentType = map[string]string{"ogg": "audio/ogg", "wav": "audio/wav"}[extension]
	}
	prefix, err := geo.EchoObjectKeyPrefix(req.SceneID, claims.EffectiveUserID())
	if err != nil {
		s.writeStoreError(w, err, "echo upload-url failed")
		return
	}
	random := make([]byte, 16)
	if _, err := rand.Read(random); err != nil {
		s.logger.Error("echo object key randomness failed", "error", err)
		writeError(w, http.StatusInternalServerError, "echo upload-url failed")
		return
	}
	objectKey := prefix + hex.EncodeToString(random) + "." + extension
	uploadURL, expiresAtMs, err := s.storage.PresignPut(
		r.Context(), objectKey, contentType, echoPresignTTL)
	if err != nil {
		s.logger.Error("echo presign put failed", "error", err)
		writeError(w, http.StatusInternalServerError, "echo upload-url failed")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"scene_id":      req.SceneID,
		"object_key":    objectKey,
		"upload_url":    uploadURL,
		"content_type":  contentType,
		"expires_at_ms": expiresAtMs,
	})
}

type createEchoRequest struct {
	SceneID     string   `json:"scene_id"`
	AnchorID    string   `json:"anchor_id"`
	NodeID      string   `json:"node_id"`
	ObjectKey   string   `json:"object_key"`
	DurationMs  int64    `json:"duration_ms"`
	Visibility  string   `json:"visibility"` // public | private (default public)
	Transcript  string   `json:"transcript"`
	Lat         *float64 `json:"lat"`
	Lng         *float64 `json:"lng"`
	ExpiresAtMs *int64   `json:"expires_at_ms"`
}

// POST /api/v1/echoes -- register an already-uploaded Echo. Public
// Echoes enter pending moderation; private ones are owner-only.
func (s *apiServer) handleCreateEcho(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	var req createEchoRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if req.Lat == nil || req.Lng == nil {
		writeError(w, http.StatusBadRequest, "lat and lng are required (WGS-84)")
		return
	}
	if req.Visibility == "" {
		req.Visibility = "public"
	}
	echo, err := s.geo.CreateEcho(r.Context(), geo.CreateEchoInput{
		SceneID:     req.SceneID,
		AnchorID:    req.AnchorID,
		NodeID:      req.NodeID,
		UserID:      claims.EffectiveUserID(),
		ObjectKey:   req.ObjectKey,
		DurationMs:  req.DurationMs,
		Visibility:  req.Visibility,
		Transcript:  req.Transcript,
		Lat:         *req.Lat,
		Lng:         *req.Lng,
		ExpiresAtMs: req.ExpiresAtMs,
	})
	if err != nil {
		s.writeStoreError(w, err, "create echo failed")
		return
	}
	if err := s.fillEchoDownloadURL(r.Context(), &echo); err != nil {
		s.logger.Error("echo download url failed", "error", err)
		writeError(w, http.StatusInternalServerError, "create echo failed")
		return
	}
	writeJSON(w, http.StatusCreated, echo)
}

// fillEchoDownloadURL attaches a playable URL: CDN for public Echoes
// when configured, otherwise a short-lived presigned GET. Private
// Echoes always use the presigned GET.
func (s *apiServer) fillEchoDownloadURL(ctx context.Context, echo *geo.Echo) error {
	if echo.Visibility == "public" {
		if downloadURL, err := s.storage.DownloadURL(echo.ObjectKey); err == nil {
			echo.DownloadURL = downloadURL
			return nil
		}
		// CDN not configured: fall through to presigned GET.
	}
	downloadURL, _, err := s.storage.PresignGet(ctx, echo.ObjectKey, echoPresignTTL)
	if err != nil {
		return err
	}
	echo.DownloadURL = downloadURL
	return nil
}

func (s *apiServer) fillEchoDownloadURLs(ctx context.Context, echoes []geo.Echo) error {
	for i := range echoes {
		if err := s.fillEchoDownloadURL(ctx, &echoes[i]); err != nil {
			return err
		}
	}
	return nil
}

// parseOptionalLatLng reads an optional lat/lng query pair: both or
// neither, WGS-84 range-checked.
func parseOptionalLatLng(r *http.Request) (lat, lng float64, present bool, err error) {
	latText := r.URL.Query().Get("lat")
	lngText := r.URL.Query().Get("lng")
	if latText == "" && lngText == "" {
		return 0, 0, false, nil
	}
	if latText == "" || lngText == "" {
		return 0, 0, false, errors.New("lat and lng must be provided together (WGS-84)")
	}
	lat, err = strconv.ParseFloat(latText, 64)
	if err != nil {
		return 0, 0, false, errors.New("lat must be a number")
	}
	lng, err = strconv.ParseFloat(lngText, 64)
	if err != nil {
		return 0, 0, false, errors.New("lng must be a number")
	}
	if err := geo.ValidateLatLng(lat, lng); err != nil {
		return 0, 0, false, errors.New("lat/lng out of range (WGS-84)")
	}
	return lat, lng, true, nil
}

// parseOptionalQueryInt strictly parses an optional integer query
// parameter (unlike queryInt, malformed values are an error).
func parseOptionalQueryInt(r *http.Request, key string) (int64, bool, error) {
	text := r.URL.Query().Get(key)
	if text == "" {
		return 0, false, nil
	}
	value, err := strconv.ParseInt(text, 10, 64)
	if err != nil {
		return 0, false, errors.New(key + " must be an integer")
	}
	return value, true, nil
}

// GET /api/v1/scenes/{sceneID}/echoes?lat&lng&radius_m&node_id&limit
// Approved unexpired public Echoes plus the viewer's own private
// ones, featured first and least-played first (fair rotation).
func (s *apiServer) handleListSceneEchoes(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	lat, lng, hasPoint, err := parseOptionalLatLng(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	radiusText := r.URL.Query().Get("radius_m")
	radiusM := 1000.0
	if radiusText != "" {
		if !hasPoint {
			writeError(w, http.StatusBadRequest, "radius_m requires lat and lng")
			return
		}
		parsed, parseErr := strconv.ParseFloat(radiusText, 64)
		if parseErr != nil {
			writeError(w, http.StatusBadRequest, "radius_m must be a number")
			return
		}
		radiusM = parsed
	}
	limitValue, _, err := parseOptionalQueryInt(r, "limit")
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	nodeID := r.URL.Query().Get("node_id")
	if len(nodeID) > 128 {
		writeError(w, http.StatusBadRequest, "node_id must be <= 128 chars")
		return
	}
	echoes, err := s.geo.ListVisibleEchoes(r.Context(),
		chi.URLParam(r, "sceneID"), claims.EffectiveUserID(), geo.ListEchoesFilter{
			NodeID:   nodeID,
			HasPoint: hasPoint,
			Lat:      lat,
			Lng:      lng,
			RadiusM:  radiusM,
			Limit:    int(limitValue),
		})
	if err != nil {
		s.writeStoreError(w, err, "list echoes failed")
		return
	}
	if err := s.fillEchoDownloadURLs(r.Context(), echoes); err != nil {
		s.logger.Error("echo download urls failed", "error", err)
		writeError(w, http.StatusInternalServerError, "list echoes failed")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"echoes":       echoes,
		"timestamp_ms": time.Now().UnixMilli(),
	})
}

// POST /api/v1/echoes/{echoID}/play -- count one playback of a
// visible Echo; invisible Echoes answer 404.
func (s *apiServer) handlePlayEcho(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	echo, err := s.geo.RecordEchoPlay(r.Context(),
		chi.URLParam(r, "echoID"), claims.EffectiveUserID())
	if err != nil {
		s.writeStoreError(w, err, "play echo failed")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"echo_id":           echo.ID,
		"play_count":        echo.PlayCount,
		"last_played_at_ms": echo.LastPlayedAtMs,
		"timestamp_ms":      time.Now().UnixMilli(),
	})
}

type reportEchoRequest struct {
	Reason string `json:"reason"`
}

// POST /api/v1/echoes/{echoID}/report -- report a visible Echo.
func (s *apiServer) handleReportEcho(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	var req reportEchoRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	report, err := s.geo.ReportEcho(r.Context(), chi.URLParam(r, "echoID"),
		claims.EffectiveUserID(), req.Reason)
	if err != nil {
		s.writeStoreError(w, err, "report echo failed")
		return
	}
	writeJSON(w, http.StatusCreated, report)
}

// DELETE /api/v1/echoes/{echoID} -- owner, scene creator or
// moderator/admin. Returns the object_key for storage cleanup.
func (s *apiServer) handleDeleteEcho(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	echoID := chi.URLParam(r, "echoID")
	objectKey, err := s.geo.DeleteEcho(r.Context(), echoID,
		claims.EffectiveUserID(), isModerator(claims))
	if err != nil {
		s.writeStoreError(w, err, "delete echo failed")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"deleted":      true,
		"echo_id":      echoID,
		"object_key":   objectKey,
		"timestamp_ms": time.Now().UnixMilli(),
	})
}

// GET /api/v1/moderation/echoes?status=pending&limit
// Moderators/admins see all scenes; creators only their own.
func (s *apiServer) handleListModerationEchoes(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	status := r.URL.Query().Get("status")
	if status == "" {
		status = "pending"
	}
	limitValue, _, err := parseOptionalQueryInt(r, "limit")
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	echoes, err := s.geo.ListModerationEchoes(r.Context(),
		claims.EffectiveUserID(), isModerator(claims), status, int(limitValue))
	if err != nil {
		s.writeStoreError(w, err, "moderation queue failed")
		return
	}
	if err := s.fillEchoDownloadURLs(r.Context(), echoes); err != nil {
		s.logger.Error("moderation download urls failed", "error", err)
		writeError(w, http.StatusInternalServerError, "moderation queue failed")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"echoes":       echoes,
		"status":       status,
		"timestamp_ms": time.Now().UnixMilli(),
	})
}

type moderateEchoRequest struct {
	Decision   string  `json:"decision"` // approved | rejected
	Reason     string  `json:"reason"`
	Transcript *string `json:"transcript"` // optional ASR result
}

// POST /api/v1/moderation/echoes/{echoID} -- moderator/admin or the
// scene creator approves or rejects an Echo.
func (s *apiServer) handleModerateEcho(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	var req moderateEchoRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	echo, err := s.geo.ModerateEcho(r.Context(), chi.URLParam(r, "echoID"),
		claims.EffectiveUserID(), isModerator(claims),
		req.Decision, req.Reason, req.Transcript)
	if err != nil {
		s.writeStoreError(w, err, "moderate echo failed")
		return
	}
	if err := s.fillEchoDownloadURL(r.Context(), &echo); err != nil {
		s.logger.Error("echo download url failed", "error", err)
		writeError(w, http.StatusInternalServerError, "moderate echo failed")
		return
	}
	writeJSON(w, http.StatusOK, echo)
}

type featureEchoRequest struct {
	Featured *bool `json:"featured"`
}

// POST /api/v1/echoes/{echoID}/feature -- scene creator or
// moderator/admin features/unfeatures an Echo (精选).
func (s *apiServer) handleFeatureEcho(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	var req featureEchoRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if req.Featured == nil {
		writeError(w, http.StatusBadRequest, "featured is required")
		return
	}
	echo, err := s.geo.SetEchoFeatured(r.Context(), chi.URLParam(r, "echoID"),
		claims.EffectiveUserID(), isModerator(claims), *req.Featured)
	if err != nil {
		s.writeStoreError(w, err, "feature echo failed")
		return
	}
	if err := s.fillEchoDownloadURL(r.Context(), &echo); err != nil {
		s.logger.Error("echo download url failed", "error", err)
		writeError(w, http.StatusInternalServerError, "feature echo failed")
		return
	}
	writeJSON(w, http.StatusOK, echo)
}
