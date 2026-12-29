package main

import (
	"net/http"
	"regexp"
	"strings"
	"time"

	"github.com/Carterbots/chartune/server/internal/geo"
)

const (
	ugcContentType = "application/json"
	ugcPresignTTL  = 15 * time.Minute
)

var ugcOwnerSegment = regexp.MustCompile(`^[A-Za-z0-9._-]{1,128}$`)

type presignPutRequest struct {
	DraftID  string `json:"draft_id"`
	FileName string `json:"file_name"`
}

// POST /api/v1/storage/presign-put signs only the requested draft file
// under the authenticated user's namespace. The client PUTs directly to S3.
func (s *apiServer) handlePresignPut(w http.ResponseWriter, r *http.Request) {
	claims, ok := claimsFrom(r)
	if !ok {
		writeError(w, http.StatusUnauthorized, "Bearer token is required")
		return
	}
	owner := claims.EffectiveUserID()
	if !ugcOwnerSegment.MatchString(owner) || owner == "." || owner == ".." {
		writeError(w, http.StatusForbidden, "account ID cannot be used for draft uploads")
		return
	}

	var req presignPutRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if err := geo.ValidateUUID(req.DraftID); err != nil {
		writeError(w, http.StatusBadRequest, "draft_id must be a UUID")
		return
	}
	if req.FileName != "score.json" && req.FileName != "manifest.json" {
		writeError(w, http.StatusBadRequest, "file_name must be score.json or manifest.json")
		return
	}

	objectKey := "ugc/" + owner + "/" + strings.ToLower(req.DraftID) + "/" + req.FileName
	uploadURL, expiresAtMs, err := s.storage.PresignPut(r.Context(), objectKey, ugcContentType, ugcPresignTTL)
	if err != nil {
		s.logger.Error("UGC presign put failed", "error", err)
		writeError(w, http.StatusInternalServerError, "draft upload URL unavailable")
		return
	}

	// A share URL is optional when the CDN is not configured.
	downloadURL, err := s.storage.DownloadURL(objectKey)
	if err != nil {
		downloadURL = ""
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"object_key":    objectKey,
		"upload_url":    uploadURL,
		"download_url":  downloadURL,
		"expires_at_ms": expiresAtMs,
	})
}
