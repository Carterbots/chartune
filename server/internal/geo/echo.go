// Echo (时空回声) persistence: upload registration, visible-Echo pull,
// playback counting, reports, moderation and featuring. Audio bytes
// never transit this server; only object keys are stored. Coordinates
// are WGS-84 with explicit lat/lng; PostGIS points are built as
// ST_MakePoint(longitude, latitude). Timestamps are UTC Unix
// milliseconds (_ms), distances are meters.
package geo

import (
	"context"
	"errors"
	"fmt"
	"path"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
)

// Sentinel errors mapped to HTTP status codes by cmd/api. Wrapped
// messages are safe to show to clients; raw SQL errors never are.
var (
	ErrNotFound     = errors.New("geo: not found")
	ErrForbidden    = errors.New("geo: forbidden")
	ErrConflict     = errors.New("geo: conflict")
	ErrInvalidInput = errors.New("geo: invalid input")
)

func invalidInput(format string, args ...any) error {
	return fmt.Errorf("%w: %s", ErrInvalidInput, fmt.Sprintf(format, args...))
}

// mapPgError translates PostgreSQL constraint failures into sentinel
// errors so handlers never leak SQL details to clients.
func mapPgError(err error) error {
	var pgErr *pgconn.PgError
	if !errors.As(err, &pgErr) {
		return err
	}
	switch pgErr.Code {
	case "23505": // unique_violation
		return fmt.Errorf("%w: already exists", ErrConflict)
	case "23503": // foreign_key_violation
		return invalidInput("referenced scene or anchor does not exist")
	case "23514": // check_violation
		return invalidInput("value violates a field constraint")
	case "22P02": // invalid_text_representation (malformed UUID)
		return invalidInput("malformed id")
	default:
		return err
	}
}

// ValidateUUID checks the canonical 8-4-4-4-12 hex UUID shape used by
// scenes/anchors/echoes/sessions primary keys.
func ValidateUUID(id string) error {
	if len(id) != 36 {
		return invalidInput("id must be a UUID")
	}
	for i, c := range id {
		switch i {
		case 8, 13, 18, 23:
			if c != '-' {
				return invalidInput("id must be a UUID")
			}
		default:
			isHex := (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
			if !isHex {
				return invalidInput("id must be a UUID")
			}
		}
	}
	return nil
}

// Echo duration bounds: docs/architecture.md §4.3 Echo slots record 3-10 seconds.
const (
	EchoMinDurationMs = 3000
	EchoMaxDurationMs = 10000
)

// ValidateEchoDurationMs enforces the 3-10 second Echo window.
func ValidateEchoDurationMs(durationMs int64) error {
	if durationMs < EchoMinDurationMs || durationMs > EchoMaxDurationMs {
		return invalidInput("duration_ms must be between %d and %d",
			EchoMinDurationMs, EchoMaxDurationMs)
	}
	return nil
}

// ValidateEchoVisibility enforces the public/private enum.
func ValidateEchoVisibility(visibility string) error {
	if visibility != "public" && visibility != "private" {
		return invalidInput("visibility must be public or private")
	}
	return nil
}

// InitialModerationStatus: public Echoes wait for moderation, private
// Echoes are visible to their owner only and need no review.
func InitialModerationStatus(visibility string) string {
	if visibility == "private" {
		return "approved"
	}
	return "pending"
}

// safeKeySegment reports whether s can be one object-key path segment
// (scene ids and user ids become key segments).
func safeKeySegment(s string) bool {
	if s == "" || s == "." || s == ".." || len(s) > 128 {
		return false
	}
	for _, c := range s {
		ok := (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
			(c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.'
		if !ok {
			return false
		}
	}
	return true
}

// EchoObjectKeyPrefix is the only prefix a user's Echo uploads for a
// scene may live under: echoes/{scene_id}/{user_id}/.
func EchoObjectKeyPrefix(sceneID, userID string) (string, error) {
	if err := ValidateUUID(sceneID); err != nil {
		return "", err
	}
	if !safeKeySegment(userID) {
		return "", invalidInput("user_id cannot be used in an object key")
	}
	return "echoes/" + sceneID + "/" + userID + "/", nil
}

// ValidateEchoObjectKey checks that objectKey was issued to this user
// for this scene (prefix ownership), is a single file directly under
// that prefix, and is .ogg or .wav audio.
func ValidateEchoObjectKey(objectKey, sceneID, userID string) error {
	prefix, err := EchoObjectKeyPrefix(sceneID, userID)
	if err != nil {
		return err
	}
	if !strings.HasPrefix(objectKey, prefix) {
		return invalidInput("object_key does not belong to this user and scene")
	}
	name := strings.TrimPrefix(objectKey, prefix)
	if name == "" || strings.Contains(name, "/") || strings.Contains(name, "\\") {
		return invalidInput("object_key must name one file under its prefix")
	}
	ext := strings.ToLower(path.Ext(name))
	if ext != ".ogg" && ext != ".wav" {
		return invalidInput("object_key extension must be .ogg or .wav")
	}
	if !safeKeySegment(strings.TrimSuffix(name, path.Ext(name))) {
		return invalidInput("object_key file name contains invalid characters")
	}
	return nil
}

// ValidateEchoExtension normalizes an upload extension request:
// "ogg", ".ogg" and "OGG" all become "ogg". Only ogg/wav are allowed.
func ValidateEchoExtension(extension string) (string, error) {
	ext := strings.ToLower(strings.TrimPrefix(strings.TrimSpace(extension), "."))
	if ext != "ogg" && ext != "wav" {
		return "", invalidInput("extension must be ogg or wav")
	}
	return ext, nil
}

// ClampLimit bounds a client-supplied page size.
func ClampLimit(limit, fallback, max int) int {
	if limit <= 0 {
		return fallback
	}
	if limit > max {
		return max
	}
	return limit
}

// Echo is one registered Echo recording. Lat/Lng are WGS-84 and null
// only for legacy rows without a location; new registrations require
// them. DownloadURL is filled by the HTTP layer (CDN or presigned).
type Echo struct {
	ID               string   `json:"id"`
	SceneID          string   `json:"scene_id"`
	AnchorID         *string  `json:"anchor_id"`
	NodeID           string   `json:"node_id"`
	UserID           string   `json:"user_id"`
	ObjectKey        string   `json:"object_key"`
	DownloadURL      string   `json:"download_url,omitempty"`
	DurationMs       int64    `json:"duration_ms"`
	Visibility       string   `json:"visibility"`
	ModerationStatus string   `json:"moderation_status"`
	ModerationReason string   `json:"moderation_reason"`
	Transcript       string   `json:"transcript"`
	Featured         bool     `json:"featured"`
	PlayCount        int64    `json:"play_count"`
	Lat              *float64 `json:"lat"`
	Lng              *float64 `json:"lng"`
	CreatedAtMs      int64    `json:"created_at_ms"`
	ExpiresAtMs      *int64   `json:"expires_at_ms"`
	ModeratedBy      string   `json:"moderated_by"`
	ModeratedAtMs    *int64   `json:"moderated_at_ms"`
	LastPlayedAtMs   *int64   `json:"last_played_at_ms"`
}

// echoColumns is the shared SELECT/RETURNING list. ST_Y is latitude,
// ST_X is longitude; nullable timestamps become nullable _ms values.
const echoColumns = `
	id::text, scene_id::text, anchor_id::text, node_id, user_id,
	object_key, duration_ms, visibility, moderation_status,
	moderation_reason, transcript, featured, play_count,
	ST_Y(location::geometry) AS lat,
	ST_X(location::geometry) AS lng,
	(EXTRACT(EPOCH FROM created_at) * 1000)::bigint AS created_at_ms,
	CASE WHEN expires_at IS NULL THEN NULL
	     ELSE (EXTRACT(EPOCH FROM expires_at) * 1000)::bigint END AS expires_at_ms,
	moderated_by,
	CASE WHEN moderated_at IS NULL THEN NULL
	     ELSE (EXTRACT(EPOCH FROM moderated_at) * 1000)::bigint END AS moderated_at_ms,
	CASE WHEN last_played_at IS NULL THEN NULL
	     ELSE (EXTRACT(EPOCH FROM last_played_at) * 1000)::bigint END AS last_played_at_ms`

// echoColumnsPrefixed is echoColumns qualified with the echoes alias
// "e" for joins against scenes (moderation queue, permission loads).
const echoColumnsPrefixed = `
	e.id::text, e.scene_id::text, e.anchor_id::text, e.node_id, e.user_id,
	e.object_key, e.duration_ms, e.visibility, e.moderation_status,
	e.moderation_reason, e.transcript, e.featured, e.play_count,
	ST_Y(e.location::geometry) AS lat,
	ST_X(e.location::geometry) AS lng,
	(EXTRACT(EPOCH FROM e.created_at) * 1000)::bigint AS created_at_ms,
	CASE WHEN e.expires_at IS NULL THEN NULL
	     ELSE (EXTRACT(EPOCH FROM e.expires_at) * 1000)::bigint END AS expires_at_ms,
	e.moderated_by,
	CASE WHEN e.moderated_at IS NULL THEN NULL
	     ELSE (EXTRACT(EPOCH FROM e.moderated_at) * 1000)::bigint END AS moderated_at_ms,
	CASE WHEN e.last_played_at IS NULL THEN NULL
	     ELSE (EXTRACT(EPOCH FROM e.last_played_at) * 1000)::bigint END AS last_played_at_ms`

func scanEcho(row pgx.Row) (Echo, error) {
	var e Echo
	err := row.Scan(&e.ID, &e.SceneID, &e.AnchorID, &e.NodeID, &e.UserID,
		&e.ObjectKey, &e.DurationMs, &e.Visibility, &e.ModerationStatus,
		&e.ModerationReason, &e.Transcript, &e.Featured, &e.PlayCount,
		&e.Lat, &e.Lng, &e.CreatedAtMs, &e.ExpiresAtMs, &e.ModeratedBy,
		&e.ModeratedAtMs, &e.LastPlayedAtMs)
	return e, err
}

func scanEchoes(rows pgx.Rows) ([]Echo, error) {
	echoes := make([]Echo, 0)
	for rows.Next() {
		e, err := scanEcho(rows)
		if err != nil {
			return nil, fmt.Errorf("geo: scan echo: %w", err)
		}
		echoes = append(echoes, e)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("geo: echo rows: %w", err)
	}
	return echoes, nil
}

// SceneCreator returns the creator_id of a scene, or ErrNotFound.
func (s *Store) SceneCreator(ctx context.Context, sceneID string) (string, error) {
	if err := ValidateUUID(sceneID); err != nil {
		return "", err
	}
	var creatorID string
	err := s.pool.QueryRow(ctx,
		`SELECT creator_id FROM scenes WHERE id = $1`, sceneID).Scan(&creatorID)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", ErrNotFound
	}
	if err != nil {
		return "", fmt.Errorf("geo: scene creator: %w", mapPgError(err))
	}
	return creatorID, nil
}

// CreateEchoInput is a validated Echo registration after direct-to-S3
// upload. Lat/Lng are WGS-84; ExpiresAtMs is optional UTC ms.
type CreateEchoInput struct {
	SceneID     string
	AnchorID    string // optional
	NodeID      string // optional echo-slot node id
	UserID      string
	ObjectKey   string
	DurationMs  int64
	Visibility  string
	Transcript  string
	Lat         float64
	Lng         float64
	ExpiresAtMs *int64
}

// CreateEcho registers an uploaded Echo. Public Echoes enter pending
// moderation; private Echoes are approved for their owner only.
func (s *Store) CreateEcho(ctx context.Context, in CreateEchoInput) (Echo, error) {
	if err := ValidateLatLng(in.Lat, in.Lng); err != nil {
		return Echo{}, invalidInput("lat/lng out of range (WGS-84)")
	}
	if err := ValidateEchoDurationMs(in.DurationMs); err != nil {
		return Echo{}, err
	}
	if err := ValidateEchoVisibility(in.Visibility); err != nil {
		return Echo{}, err
	}
	if err := ValidateEchoObjectKey(in.ObjectKey, in.SceneID, in.UserID); err != nil {
		return Echo{}, err
	}
	if len(in.NodeID) > 128 || len(in.Transcript) > 4000 {
		return Echo{}, invalidInput("node_id or transcript too long")
	}
	if in.ExpiresAtMs != nil {
		nowMs := time.Now().UnixMilli()
		if *in.ExpiresAtMs <= nowMs {
			return Echo{}, invalidInput("expires_at_ms must be in the future")
		}
		if *in.ExpiresAtMs > nowMs+10*366*24*60*60*1000 {
			return Echo{}, invalidInput("expires_at_ms is too far in the future")
		}
	}
	if _, err := s.SceneCreator(ctx, in.SceneID); err != nil {
		return Echo{}, err
	}
	var anchorID *string
	if in.AnchorID != "" {
		if err := ValidateUUID(in.AnchorID); err != nil {
			return Echo{}, err
		}
		var exists bool
		err := s.pool.QueryRow(ctx,
			`SELECT EXISTS (SELECT 1 FROM sound_anchors
			                WHERE id = $1 AND scene_id = $2)`,
			in.AnchorID, in.SceneID).Scan(&exists)
		if err != nil {
			return Echo{}, fmt.Errorf("geo: echo anchor check: %w", mapPgError(err))
		}
		if !exists {
			return Echo{}, invalidInput("anchor_id does not belong to this scene")
		}
		anchorID = &in.AnchorID
	}
	// $9 = longitude, $10 = latitude (ST_MakePoint(lng, lat)).
	const query = `
		INSERT INTO echoes (scene_id, anchor_id, node_id, user_id, object_key,
		                    duration_ms, visibility, moderation_status,
		                    transcript, location, expires_at)
		VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $11,
		        ST_SetSRID(ST_MakePoint($9, $10), 4326)::geography,
		        CASE WHEN $12::bigint IS NULL THEN NULL
		             ELSE to_timestamp($12::double precision / 1000.0) END)
		RETURNING ` + echoColumns
	echo, err := scanEcho(s.pool.QueryRow(ctx, query,
		in.SceneID, anchorID, in.NodeID, in.UserID, in.ObjectKey,
		in.DurationMs, in.Visibility, InitialModerationStatus(in.Visibility),
		in.Lng, in.Lat, in.Transcript, in.ExpiresAtMs))
	if err != nil {
		return Echo{}, fmt.Errorf("geo: create echo: %w", mapPgError(err))
	}
	return echo, nil
}

// ListEchoesFilter narrows the visible-Echo pull. HasPoint enables the
// radius filter around the WGS-84 (Lat, Lng) point, RadiusM in meters.
type ListEchoesFilter struct {
	NodeID   string
	HasPoint bool
	Lat      float64
	Lng      float64
	RadiusM  float64
	Limit    int
}

// ListVisibleEchoes returns unexpired approved public Echoes of a
// scene plus the viewer's own private Echoes, featured first and
// least-played first (fair rotation so new Echoes get heard).
func (s *Store) ListVisibleEchoes(ctx context.Context, sceneID, viewerID string, filter ListEchoesFilter) ([]Echo, error) {
	if _, err := s.SceneCreator(ctx, sceneID); err != nil {
		return nil, err
	}
	if filter.HasPoint {
		if err := ValidateLatLng(filter.Lat, filter.Lng); err != nil {
			return nil, invalidInput("lat/lng out of range (WGS-84)")
		}
		if filter.RadiusM <= 0 || filter.RadiusM > 50000 {
			return nil, invalidInput("radius_m must be in (0, 50000]")
		}
	}
	limit := ClampLimit(filter.Limit, 20, 100)
	// $4 = longitude, $5 = latitude, $6 = radius in meters.
	const query = `
		SELECT ` + echoColumns + `
		FROM echoes
		WHERE scene_id = $1
		  AND moderation_status = 'approved'
		  AND (expires_at IS NULL OR expires_at > now())
		  AND (visibility = 'public'
		       OR (visibility = 'private' AND user_id = $2))
		  AND ($3 = '' OR node_id = $3)
		  AND (NOT $7::boolean
		       OR (location IS NOT NULL AND ST_DWithin(location,
		           ST_SetSRID(ST_MakePoint($4, $5), 4326)::geography, $6)))
		ORDER BY featured DESC, play_count ASC, created_at ASC
		LIMIT $8`
	rows, err := s.pool.Query(ctx, query, sceneID, viewerID, filter.NodeID,
		filter.Lng, filter.Lat, filter.RadiusM, filter.HasPoint, limit)
	if err != nil {
		return nil, fmt.Errorf("geo: list echoes: %w", mapPgError(err))
	}
	defer rows.Close()
	return scanEchoes(rows)
}

// visibleEchoCondition is the SQL predicate for "viewer may hear this
// Echo": approved, unexpired, and public or owned by the viewer ($2).
const visibleEchoCondition = `
	moderation_status = 'approved'
	AND (expires_at IS NULL OR expires_at > now())
	AND (visibility = 'public' OR (visibility = 'private' AND user_id = $2))`

// RecordEchoPlay increments play_count only when the Echo is visible
// to the viewer; otherwise ErrNotFound (invisible == nonexistent).
func (s *Store) RecordEchoPlay(ctx context.Context, echoID, viewerID string) (Echo, error) {
	if err := ValidateUUID(echoID); err != nil {
		return Echo{}, err
	}
	query := `
		UPDATE echoes
		SET play_count = play_count + 1, last_played_at = now(), updated_at = now()
		WHERE id = $1 AND ` + visibleEchoCondition + `
		RETURNING ` + echoColumns
	echo, err := scanEcho(s.pool.QueryRow(ctx, query, echoID, viewerID))
	if errors.Is(err, pgx.ErrNoRows) {
		return Echo{}, ErrNotFound
	}
	if err != nil {
		return Echo{}, fmt.Errorf("geo: record echo play: %w", mapPgError(err))
	}
	return echo, nil
}

// EchoReport is one stored user report against an Echo.
type EchoReport struct {
	ID          string `json:"id"`
	EchoID      string `json:"echo_id"`
	ReporterID  string `json:"reporter_id"`
	Reason      string `json:"reason"`
	Status      string `json:"status"`
	CreatedAtMs int64  `json:"created_at_ms"`
}

// ValidateReportReason trims and bounds a report/moderation reason.
func ValidateReportReason(reason string) (string, error) {
	trimmed := strings.TrimSpace(reason)
	if trimmed == "" || len(trimmed) > 1000 {
		return "", invalidInput("reason is required and must be <= 1000 chars")
	}
	return trimmed, nil
}

// ReportEcho stores a report against an Echo visible to the reporter.
// Re-reporting updates the reporter's existing report.
func (s *Store) ReportEcho(ctx context.Context, echoID, reporterID, reason string) (EchoReport, error) {
	if err := ValidateUUID(echoID); err != nil {
		return EchoReport{}, err
	}
	trimmed, err := ValidateReportReason(reason)
	if err != nil {
		return EchoReport{}, err
	}
	query := `
		INSERT INTO echo_reports (echo_id, reporter_id, reason)
		SELECT id, $2, $3 FROM echoes
		WHERE id = $1 AND ` + visibleEchoCondition + `
		ON CONFLICT (echo_id, reporter_id) DO UPDATE
		    SET reason = EXCLUDED.reason, status = 'pending', updated_at = now()
		RETURNING id::text, echo_id::text, reporter_id, reason, status,
		          (EXTRACT(EPOCH FROM created_at) * 1000)::bigint`
	var report EchoReport
	err = s.pool.QueryRow(ctx, query, echoID, reporterID, trimmed).Scan(
		&report.ID, &report.EchoID, &report.ReporterID, &report.Reason,
		&report.Status, &report.CreatedAtMs)
	if errors.Is(err, pgx.ErrNoRows) {
		return EchoReport{}, ErrNotFound
	}
	if err != nil {
		return EchoReport{}, fmt.Errorf("geo: report echo: %w", mapPgError(err))
	}
	return report, nil
}

// echoWithCreator loads an Echo plus its scene creator for permission
// checks (owner / scene creator / moderator).
func (s *Store) echoWithCreator(ctx context.Context, echoID string) (Echo, string, error) {
	if err := ValidateUUID(echoID); err != nil {
		return Echo{}, "", err
	}
	query := `SELECT ` + echoColumnsPrefixed + `, s.creator_id
		FROM echoes e JOIN scenes s ON s.id = e.scene_id
		WHERE e.id = $1`
	// scanEcho cannot read the trailing creator column, so scan fully.
	var e Echo
	var creatorID string
	err := s.pool.QueryRow(ctx, query, echoID).Scan(
		&e.ID, &e.SceneID, &e.AnchorID, &e.NodeID, &e.UserID,
		&e.ObjectKey, &e.DurationMs, &e.Visibility, &e.ModerationStatus,
		&e.ModerationReason, &e.Transcript, &e.Featured, &e.PlayCount,
		&e.Lat, &e.Lng, &e.CreatedAtMs, &e.ExpiresAtMs, &e.ModeratedBy,
		&e.ModeratedAtMs, &e.LastPlayedAtMs, &creatorID)
	if errors.Is(err, pgx.ErrNoRows) {
		return Echo{}, "", ErrNotFound
	}
	if err != nil {
		return Echo{}, "", fmt.Errorf("geo: load echo: %w", mapPgError(err))
	}
	return e, creatorID, nil
}

// DeleteEcho removes an Echo when the requester is its owner, the
// scene creator, or a moderator/admin. It returns the object_key so
// the caller can clean up object storage.
func (s *Store) DeleteEcho(ctx context.Context, echoID, requesterID string, isModerator bool) (string, error) {
	echo, creatorID, err := s.echoWithCreator(ctx, echoID)
	if err != nil {
		return "", err
	}
	if !isModerator && requesterID != echo.UserID && requesterID != creatorID {
		return "", ErrForbidden
	}
	tag, err := s.pool.Exec(ctx, `DELETE FROM echoes WHERE id = $1`, echoID)
	if err != nil {
		return "", fmt.Errorf("geo: delete echo: %w", mapPgError(err))
	}
	if tag.RowsAffected() == 0 {
		return "", ErrNotFound
	}
	return echo.ObjectKey, nil
}

// ValidateModerationStatus enforces the moderation queue enum.
func ValidateModerationStatus(status string) error {
	switch status {
	case "pending", "approved", "rejected":
		return nil
	default:
		return invalidInput("status must be pending, approved or rejected")
	}
}

// ListModerationEchoes returns the moderation queue oldest-first.
// Moderators/admins see every scene; creators see only their own
// scenes' Echoes; anyone else gets ErrForbidden.
func (s *Store) ListModerationEchoes(ctx context.Context, requesterID string, isModerator bool, status string, limit int) ([]Echo, error) {
	if err := ValidateModerationStatus(status); err != nil {
		return nil, err
	}
	if !isModerator {
		var ownsScene bool
		err := s.pool.QueryRow(ctx,
			`SELECT EXISTS (SELECT 1 FROM scenes WHERE creator_id = $1)`,
			requesterID).Scan(&ownsScene)
		if err != nil {
			return nil, fmt.Errorf("geo: moderation creator check: %w", mapPgError(err))
		}
		if !ownsScene {
			return nil, ErrForbidden
		}
	}
	limit = ClampLimit(limit, 50, 100)
	query := `SELECT ` + echoColumnsPrefixed + `
		FROM echoes e JOIN scenes s ON s.id = e.scene_id
		WHERE e.moderation_status = $1
		  AND e.visibility = 'public'
		  AND ($3::boolean OR s.creator_id = $2)
		ORDER BY e.created_at ASC
		LIMIT $4`
	rows, err := s.pool.Query(ctx, query, status, requesterID, isModerator, limit)
	if err != nil {
		return nil, fmt.Errorf("geo: moderation queue: %w", mapPgError(err))
	}
	defer rows.Close()
	return scanEchoes(rows)
}

// ModerateEcho approves or rejects an Echo. Only a moderator/admin or
// the scene creator may decide; the decision, reason, optional ASR
// transcript and moderator identity are recorded.
func (s *Store) ModerateEcho(ctx context.Context, echoID, requesterID string, isModerator bool, decision, reason string, transcript *string) (Echo, error) {
	if decision != "approved" && decision != "rejected" {
		return Echo{}, invalidInput("decision must be approved or rejected")
	}
	if len(reason) > 1000 {
		return Echo{}, invalidInput("reason must be <= 1000 chars")
	}
	if transcript != nil && len(*transcript) > 4000 {
		return Echo{}, invalidInput("transcript must be <= 4000 chars")
	}
	echo, creatorID, err := s.echoWithCreator(ctx, echoID)
	if err != nil {
		return Echo{}, err
	}
	if echo.Visibility == "private" {
		// Private Echoes are owner-only and auto-approved; they are
		// never part of moderation.
		return Echo{}, ErrForbidden
	}
	if !isModerator && requesterID != creatorID {
		return Echo{}, ErrForbidden
	}
	const query = `
		UPDATE echoes
		SET moderation_status = $2, moderation_reason = $3,
		    moderated_by = $4, moderated_at = now(), updated_at = now(),
		    transcript = COALESCE($5, transcript)
		WHERE id = $1
		RETURNING ` + echoColumns
	moderated, err := scanEcho(s.pool.QueryRow(ctx, query,
		echoID, decision, strings.TrimSpace(reason), requesterID, transcript))
	if errors.Is(err, pgx.ErrNoRows) {
		return Echo{}, ErrNotFound
	}
	if err != nil {
		return Echo{}, fmt.Errorf("geo: moderate echo: %w", mapPgError(err))
	}
	return moderated, nil
}

// SetEchoFeatured marks or unmarks an Echo as featured (精选). Only
// the scene creator or a moderator/admin may feature Echoes.
func (s *Store) SetEchoFeatured(ctx context.Context, echoID, requesterID string, isModerator, featured bool) (Echo, error) {
	existing, creatorID, err := s.echoWithCreator(ctx, echoID)
	if err != nil {
		return Echo{}, err
	}
	if existing.Visibility == "private" && requesterID != existing.UserID {
		return Echo{}, ErrForbidden
	}
	if !isModerator && requesterID != creatorID {
		return Echo{}, ErrForbidden
	}
	const query = `
		UPDATE echoes SET featured = $2, updated_at = now()
		WHERE id = $1
		RETURNING ` + echoColumns
	echo, err := scanEcho(s.pool.QueryRow(ctx, query, echoID, featured))
	if errors.Is(err, pgx.ErrNoRows) {
		return Echo{}, ErrNotFound
	}
	if err != nil {
		return Echo{}, fmt.Errorf("geo: feature echo: %w", mapPgError(err))
	}
	return echo, nil
}
