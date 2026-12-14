// Walk-session ingestion and creator spatial analytics: completion
// rate (完走率), branch distribution (分支分布), weather triggers,
// dwell node heat and Echo retention (Echo 留存). Explicit SQL
// aggregation only. Coordinates are WGS-84 lat/lng, timestamps UTC
// Unix milliseconds (_ms), distances meters.
package geo

import (
	"context"
	"errors"
	"fmt"
	"math"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

// ValidateTimestampMs bounds a client-supplied UTC ms timestamp:
// positive, at most 5 minutes of clock skew into the future, and at
// most one year in the past (offline walks uploaded late).
func ValidateTimestampMs(ms, nowMs int64) error {
	if ms <= 0 {
		return invalidInput("timestamp_ms must be positive")
	}
	if ms > nowMs+5*60*1000 {
		return invalidInput("timestamp_ms is too far in the future")
	}
	if ms < nowMs-366*24*60*60*1000 {
		return invalidInput("timestamp_ms is too far in the past")
	}
	return nil
}

// Rate returns numerator/denominator, or 0 when denominator is 0 so
// empty dashboards report 0 instead of NaN.
func Rate(numerator, denominator int64) float64 {
	if denominator <= 0 {
		return 0
	}
	return float64(numerator) / float64(denominator)
}

// WalkSession is one listener walk through one scene.
type WalkSession struct {
	ID            string  `json:"id"`
	SceneID       string  `json:"scene_id"`
	UserID        string  `json:"user_id"`
	Status        string  `json:"status"` // started | completed | abandoned
	StartedAtMs   int64   `json:"started_at_ms"`
	EndedAtMs     *int64  `json:"ended_at_ms"`
	DurationMs    int64   `json:"duration_ms"`
	DistanceM     float64 `json:"distance_m"`
	EndingNodeID  string  `json:"ending_node_id"`
	CreatedAtMs   int64   `json:"created_at_ms"`
	UpdatedAtMs   int64   `json:"updated_at_ms"`
}

const walkSessionColumns = `
	id::text, scene_id::text, user_id, status,
	(EXTRACT(EPOCH FROM started_at) * 1000)::bigint AS started_at_ms,
	CASE WHEN ended_at IS NULL THEN NULL
	     ELSE (EXTRACT(EPOCH FROM ended_at) * 1000)::bigint END AS ended_at_ms,
	duration_ms, distance_m, ending_node_id,
	(EXTRACT(EPOCH FROM created_at) * 1000)::bigint AS created_at_ms,
	(EXTRACT(EPOCH FROM updated_at) * 1000)::bigint AS updated_at_ms`

func scanWalkSession(row pgx.Row) (WalkSession, error) {
	var ws WalkSession
	err := row.Scan(&ws.ID, &ws.SceneID, &ws.UserID, &ws.Status,
		&ws.StartedAtMs, &ws.EndedAtMs, &ws.DurationMs, &ws.DistanceM,
		&ws.EndingNodeID, &ws.CreatedAtMs, &ws.UpdatedAtMs)
	return ws, err
}

// CreateWalkSession starts a walk session for an existing scene.
// StartedAtMs is optional; server time is used when omitted.
func (s *Store) CreateWalkSession(ctx context.Context, sceneID, userID string, startedAtMs *int64) (WalkSession, error) {
	if _, err := s.SceneCreator(ctx, sceneID); err != nil {
		return WalkSession{}, err
	}
	if startedAtMs != nil {
		if err := ValidateTimestampMs(*startedAtMs, time.Now().UnixMilli()); err != nil {
			return WalkSession{}, err
		}
	}
	const query = `
		INSERT INTO walk_sessions (scene_id, user_id, started_at)
		VALUES ($1, $2,
		        CASE WHEN $3::bigint IS NULL THEN now()
		             ELSE to_timestamp($3::double precision / 1000.0) END)
		RETURNING ` + walkSessionColumns
	session, err := scanWalkSession(s.pool.QueryRow(ctx, query, sceneID, userID, startedAtMs))
	if err != nil {
		return WalkSession{}, fmt.Errorf("geo: create walk session: %w", mapPgError(err))
	}
	return session, nil
}

// Walk event types accepted from clients; mirrors the CHECK in
// migration 0002.
var walkEventTypes = map[string]bool{
	"node_enter": true, "node_exit": true, "dwell": true,
	"branch_choice": true, "weather_trigger": true,
	"echo_played": true, "echo_recorded": true,
	"rendezvous": true, "off_route": true, "route_recovered": true,
	"segment_change": true, "ending_reached": true,
}

// MaxWalkEventsPerBatch bounds one events upload.
const MaxWalkEventsPerBatch = 100

// WalkEventInput is one client-reported walk event. Lat/Lng are
// optional WGS-84 and must appear together; OccurredAtMs is optional
// UTC ms (server time when omitted).
type WalkEventInput struct {
	EventType    string   `json:"event_type"`
	NodeID       string   `json:"node_id"`
	ChoiceID     string   `json:"choice_id"`
	WeatherCode  *int     `json:"weather_code"`
	DwellMs      int64    `json:"dwell_ms"`
	Lat          *float64 `json:"lat"`
	Lng          *float64 `json:"lng"`
	OccurredAtMs *int64   `json:"occurred_at_ms"`
}

// ValidateWalkEvent checks one event's enum and conditional fields:
// branch_choice requires choice_id, weather_trigger requires
// weather_code, lat/lng must be a valid WGS-84 pair.
func ValidateWalkEvent(event WalkEventInput, nowMs int64) error {
	if !walkEventTypes[event.EventType] {
		return invalidInput("event_type %q is not supported", event.EventType)
	}
	if len(event.NodeID) > 128 || len(event.ChoiceID) > 128 {
		return invalidInput("node_id and choice_id must be <= 128 chars")
	}
	if event.EventType == "branch_choice" && strings.TrimSpace(event.ChoiceID) == "" {
		return invalidInput("branch_choice events require choice_id")
	}
	if event.EventType == "weather_trigger" && event.WeatherCode == nil {
		return invalidInput("weather_trigger events require weather_code")
	}
	if event.WeatherCode != nil && *event.WeatherCode < 0 {
		return invalidInput("weather_code must be >= 0")
	}
	if event.DwellMs < 0 || event.DwellMs > 24*60*60*1000 {
		return invalidInput("dwell_ms must be between 0 and 86400000")
	}
	if (event.Lat == nil) != (event.Lng == nil) {
		return invalidInput("lat and lng must be provided together (WGS-84)")
	}
	if event.Lat != nil {
		if err := ValidateLatLng(*event.Lat, *event.Lng); err != nil {
			return invalidInput("lat/lng out of range (WGS-84)")
		}
	}
	if event.OccurredAtMs != nil {
		if err := ValidateTimestampMs(*event.OccurredAtMs, nowMs); err != nil {
			return err
		}
	}
	return nil
}

// ValidateWalkEventBatch checks batch size and every event.
func ValidateWalkEventBatch(events []WalkEventInput, nowMs int64) error {
	if len(events) == 0 {
		return invalidInput("events must not be empty")
	}
	if len(events) > MaxWalkEventsPerBatch {
		return invalidInput("events must contain at most %d items", MaxWalkEventsPerBatch)
	}
	for i, event := range events {
		if err := ValidateWalkEvent(event, nowMs); err != nil {
			return invalidInput("events[%d]: %s", i, strings.TrimPrefix(err.Error(), "geo: invalid input: "))
		}
	}
	return nil
}

// AddWalkEvents appends a batch of events to the requester's own
// still-started session, atomically. Other users' sessions are
// forbidden; finished sessions conflict.
func (s *Store) AddWalkEvents(ctx context.Context, sessionID, userID string, events []WalkEventInput) (int, error) {
	if err := ValidateUUID(sessionID); err != nil {
		return 0, err
	}
	if err := ValidateWalkEventBatch(events, time.Now().UnixMilli()); err != nil {
		return 0, err
	}
	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return 0, fmt.Errorf("geo: begin walk events: %w", err)
	}
	defer tx.Rollback(ctx)

	var sceneID, ownerID, status string
	err = tx.QueryRow(ctx,
		`SELECT scene_id::text, user_id, status FROM walk_sessions
		 WHERE id = $1 FOR UPDATE`, sessionID).Scan(&sceneID, &ownerID, &status)
	if errors.Is(err, pgx.ErrNoRows) {
		return 0, ErrNotFound
	}
	if err != nil {
		return 0, fmt.Errorf("geo: load walk session: %w", mapPgError(err))
	}
	if ownerID != userID {
		return 0, ErrForbidden
	}
	if status != "started" {
		return 0, fmt.Errorf("%w: walk session already finished", ErrConflict)
	}
	// $8 = longitude, $7 = latitude (ST_MakePoint(lng, lat)); the
	// point is NULL when the event carries no GPS fix.
	const insert = `
		INSERT INTO walk_events (session_id, scene_id, event_type, node_id,
		                         choice_id, weather_code, dwell_ms,
		                         location, occurred_at)
		VALUES ($1, $2, $3, $4, $5, $6, $9,
		        CASE WHEN $7::double precision IS NULL THEN NULL
		             ELSE ST_SetSRID(ST_MakePoint($8, $7), 4326)::geography END,
		        CASE WHEN $10::bigint IS NULL THEN now()
		             ELSE to_timestamp($10::double precision / 1000.0) END)`
	for _, event := range events {
		if _, err := tx.Exec(ctx, insert, sessionID, sceneID, event.EventType,
			event.NodeID, event.ChoiceID, event.WeatherCode,
			event.Lat, event.Lng, event.DwellMs, event.OccurredAtMs); err != nil {
			return 0, fmt.Errorf("geo: insert walk event: %w", mapPgError(err))
		}
	}
	if err := tx.Commit(ctx); err != nil {
		return 0, fmt.Errorf("geo: commit walk events: %w", mapPgError(err))
	}
	return len(events), nil
}

// FinishWalkSessionInput closes a session as completed or abandoned.
type FinishWalkSessionInput struct {
	Status       string
	EndedAtMs    *int64
	DurationMs   *int64 // derived from ended-started when omitted
	DistanceM    float64
	EndingNodeID string
}

// ValidateFinishStatus enforces the terminal session states.
func ValidateFinishStatus(status string) error {
	if status != "completed" && status != "abandoned" {
		return invalidInput("status must be completed or abandoned")
	}
	return nil
}

// FinishWalkSession closes the requester's own started session.
// Finishing twice is a conflict (409).
func (s *Store) FinishWalkSession(ctx context.Context, sessionID, userID string, in FinishWalkSessionInput) (WalkSession, error) {
	if err := ValidateUUID(sessionID); err != nil {
		return WalkSession{}, err
	}
	if err := ValidateFinishStatus(in.Status); err != nil {
		return WalkSession{}, err
	}
	if in.DurationMs != nil && (*in.DurationMs < 0 || *in.DurationMs > 7*24*60*60*1000) {
		return WalkSession{}, invalidInput("duration_ms must be between 0 and 604800000")
	}
	if math.IsNaN(in.DistanceM) || math.IsInf(in.DistanceM, 0) ||
		in.DistanceM < 0 || in.DistanceM > 1000000 {
		return WalkSession{}, invalidInput("distance_m must be between 0 and 1000000")
	}
	if len(in.EndingNodeID) > 128 {
		return WalkSession{}, invalidInput("ending_node_id must be <= 128 chars")
	}
	if in.EndedAtMs != nil {
		if err := ValidateTimestampMs(*in.EndedAtMs, time.Now().UnixMilli()); err != nil {
			return WalkSession{}, err
		}
	}

	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return WalkSession{}, fmt.Errorf("geo: begin finish session: %w", err)
	}
	defer tx.Rollback(ctx)

	var ownerID, status string
	var startedAtMs int64
	err = tx.QueryRow(ctx,
		`SELECT user_id, status,
		        (EXTRACT(EPOCH FROM started_at) * 1000)::bigint
		 FROM walk_sessions WHERE id = $1 FOR UPDATE`, sessionID).
		Scan(&ownerID, &status, &startedAtMs)
	if errors.Is(err, pgx.ErrNoRows) {
		return WalkSession{}, ErrNotFound
	}
	if err != nil {
		return WalkSession{}, fmt.Errorf("geo: load walk session: %w", mapPgError(err))
	}
	if ownerID != userID {
		return WalkSession{}, ErrForbidden
	}
	if status != "started" {
		return WalkSession{}, fmt.Errorf("%w: walk session already finished", ErrConflict)
	}
	endedAtMs := time.Now().UnixMilli()
	if in.EndedAtMs != nil {
		endedAtMs = *in.EndedAtMs
	}
	if endedAtMs < startedAtMs {
		return WalkSession{}, invalidInput("ended_at_ms must not be before started_at_ms")
	}
	durationMs := endedAtMs - startedAtMs
	if in.DurationMs != nil {
		durationMs = *in.DurationMs
	}
	const query = `
		UPDATE walk_sessions
		SET status = $2,
		    ended_at = to_timestamp($3::double precision / 1000.0),
		    duration_ms = $4, distance_m = $5, ending_node_id = $6,
		    updated_at = now()
		WHERE id = $1 AND status = 'started'
		RETURNING ` + walkSessionColumns
	session, err := scanWalkSession(tx.QueryRow(ctx, query, sessionID,
		in.Status, endedAtMs, durationMs, in.DistanceM, in.EndingNodeID))
	if errors.Is(err, pgx.ErrNoRows) {
		return WalkSession{}, fmt.Errorf("%w: walk session already finished", ErrConflict)
	}
	if err != nil {
		return WalkSession{}, fmt.Errorf("geo: finish walk session: %w", mapPgError(err))
	}
	if err := tx.Commit(ctx); err != nil {
		return WalkSession{}, fmt.Errorf("geo: commit finish session: %w", mapPgError(err))
	}
	return session, nil
}

// BranchChoice is one cell of the branch distribution.
type BranchChoice struct {
	NodeID   string  `json:"node_id"`
	ChoiceID string  `json:"choice_id"`
	Count    int64   `json:"count"`
	Share    float64 `json:"share"`
}

// WeatherTriggerCount counts weather_trigger events per weather code.
type WeatherTriggerCount struct {
	WeatherCode int   `json:"weather_code"`
	Count       int64 `json:"count"`
}

// NodeHeat aggregates dwell events per node for the heat map. Lat/Lng
// are the mean WGS-84 dwell position, null when no event had a fix.
type NodeHeat struct {
	NodeID       string   `json:"node_id"`
	DwellCount   int64    `json:"dwell_count"`
	TotalDwellMs int64    `json:"total_dwell_ms"`
	Lat          *float64 `json:"lat"`
	Lng          *float64 `json:"lng"`
}

// EchoStats summarizes Echo submission, moderation and retention.
// Retained = approved and not yet expired (still hearable today);
// RetentionRate = retained / submitted in the window.
type EchoStats struct {
	Submitted     int64   `json:"submitted"`
	Approved      int64   `json:"approved"`
	Pending       int64   `json:"pending"`
	Rejected      int64   `json:"rejected"`
	Public        int64   `json:"public"`
	Private       int64   `json:"private"`
	Plays         int64   `json:"plays"`
	Retained      int64   `json:"retained"`
	RetentionRate float64 `json:"retention_rate"`
}

// DailyWalkCount is one UTC day of the started/completed series.
type DailyWalkCount struct {
	DayStartMs int64 `json:"day_start_ms"`
	Started    int64 `json:"started"`
	Completed  int64 `json:"completed"`
}

// SceneAnalytics is the creator dashboard payload for one scene and
// one UTC-ms window [FromMs, ToMs). Sessions and Echoes are counted
// by their start/creation time inside the window; events by their
// occurred time. Empty windows report zeros and empty arrays.
type SceneAnalytics struct {
	SceneID            string                `json:"scene_id"`
	FromMs             int64                 `json:"from_ms"`
	ToMs               int64                 `json:"to_ms"`
	Started            int64                 `json:"started"`
	Completed          int64                 `json:"completed"`
	Abandoned          int64                 `json:"abandoned"`
	CompletionRate     float64               `json:"completion_rate"`
	UniqueWalkers      int64                 `json:"unique_walkers"`
	AvgDurationMs      float64               `json:"avg_duration_ms"`
	AvgDistanceM       float64               `json:"avg_distance_m"`
	BranchDistribution []BranchChoice        `json:"branch_distribution"`
	WeatherTriggers    []WeatherTriggerCount `json:"weather_triggers"`
	NodeHeat           []NodeHeat            `json:"node_heat"`
	Echo               EchoStats             `json:"echo"`
	Daily              []DailyWalkCount      `json:"daily"`
}

// MaxAnalyticsWindowMs bounds one dashboard query to about a year.
const MaxAnalyticsWindowMs = 366 * 24 * 60 * 60 * 1000

// ValidateAnalyticsWindow checks the [fromMs, toMs) UTC-ms window.
func ValidateAnalyticsWindow(fromMs, toMs int64) error {
	if fromMs <= 0 || toMs <= 0 || fromMs >= toMs {
		return invalidInput("from_ms must be positive and before to_ms")
	}
	if toMs-fromMs > MaxAnalyticsWindowMs {
		return invalidInput("analytics window must be at most 366 days")
	}
	return nil
}

// SceneAnalyticsForCreator aggregates the dashboard for a scene. Only
// the scene creator or a moderator/admin may read it.
func (s *Store) SceneAnalyticsForCreator(ctx context.Context, sceneID, requesterID string, isModerator bool, fromMs, toMs int64) (SceneAnalytics, error) {
	if err := ValidateAnalyticsWindow(fromMs, toMs); err != nil {
		return SceneAnalytics{}, err
	}
	creatorID, err := s.SceneCreator(ctx, sceneID)
	if err != nil {
		return SceneAnalytics{}, err
	}
	if !isModerator && requesterID != creatorID {
		return SceneAnalytics{}, ErrForbidden
	}
	out := SceneAnalytics{
		SceneID:            sceneID,
		FromMs:             fromMs,
		ToMs:               toMs,
		BranchDistribution: make([]BranchChoice, 0),
		WeatherTriggers:    make([]WeatherTriggerCount, 0),
		NodeHeat:           make([]NodeHeat, 0),
		Daily:              make([]DailyWalkCount, 0),
	}
	// Window bounds as timestamptz from UTC ms.
	const fromExpr = `to_timestamp($2::double precision / 1000.0)`
	const toExpr = `to_timestamp($3::double precision / 1000.0)`

	// Session totals: completion rate, unique walkers, completed means.
	err = s.pool.QueryRow(ctx, `
		SELECT COUNT(*),
		       COUNT(*) FILTER (WHERE status = 'completed'),
		       COUNT(*) FILTER (WHERE status = 'abandoned'),
		       COUNT(DISTINCT user_id),
		       COALESCE(AVG(duration_ms) FILTER (WHERE status = 'completed'), 0)::double precision,
		       COALESCE(AVG(distance_m) FILTER (WHERE status = 'completed'), 0)
		FROM walk_sessions
		WHERE scene_id = $1 AND started_at >= `+fromExpr+` AND started_at < `+toExpr,
		sceneID, fromMs, toMs).Scan(&out.Started, &out.Completed,
		&out.Abandoned, &out.UniqueWalkers, &out.AvgDurationMs, &out.AvgDistanceM)
	if err != nil {
		return SceneAnalytics{}, fmt.Errorf("geo: analytics sessions: %w", mapPgError(err))
	}
	out.CompletionRate = Rate(out.Completed, out.Started)

	// Branch distribution over branch_choice events in the window.
	branchRows, err := s.pool.Query(ctx, `
		SELECT node_id, choice_id, COUNT(*)
		FROM walk_events
		WHERE scene_id = $1 AND event_type = 'branch_choice'
		  AND occurred_at >= `+fromExpr+` AND occurred_at < `+toExpr+`
		GROUP BY node_id, choice_id
		ORDER BY COUNT(*) DESC, node_id ASC, choice_id ASC`,
		sceneID, fromMs, toMs)
	if err != nil {
		return SceneAnalytics{}, fmt.Errorf("geo: analytics branches: %w", mapPgError(err))
	}
	var branchTotal int64
	for branchRows.Next() {
		var cell BranchChoice
		if err := branchRows.Scan(&cell.NodeID, &cell.ChoiceID, &cell.Count); err != nil {
			branchRows.Close()
			return SceneAnalytics{}, fmt.Errorf("geo: scan branch: %w", err)
		}
		branchTotal += cell.Count
		out.BranchDistribution = append(out.BranchDistribution, cell)
	}
	if err := branchRows.Err(); err != nil {
		return SceneAnalytics{}, fmt.Errorf("geo: analytics branch rows: %w", err)
	}
	branchRows.Close()
	for i := range out.BranchDistribution {
		out.BranchDistribution[i].Share = Rate(out.BranchDistribution[i].Count, branchTotal)
	}

	// Weather trigger counts per internal weather_code.
	weatherRows, err := s.pool.Query(ctx, `
		SELECT weather_code, COUNT(*)
		FROM walk_events
		WHERE scene_id = $1 AND event_type = 'weather_trigger'
		  AND weather_code IS NOT NULL
		  AND occurred_at >= `+fromExpr+` AND occurred_at < `+toExpr+`
		GROUP BY weather_code
		ORDER BY COUNT(*) DESC, weather_code ASC`,
		sceneID, fromMs, toMs)
	if err != nil {
		return SceneAnalytics{}, fmt.Errorf("geo: analytics weather: %w", mapPgError(err))
	}
	for weatherRows.Next() {
		var cell WeatherTriggerCount
		if err := weatherRows.Scan(&cell.WeatherCode, &cell.Count); err != nil {
			weatherRows.Close()
			return SceneAnalytics{}, fmt.Errorf("geo: scan weather trigger: %w", err)
		}
		out.WeatherTriggers = append(out.WeatherTriggers, cell)
	}
	if err := weatherRows.Err(); err != nil {
		return SceneAnalytics{}, fmt.Errorf("geo: analytics weather rows: %w", err)
	}
	weatherRows.Close()

	// Dwell node heat: count, total dwell, mean WGS-84 position.
	heatRows, err := s.pool.Query(ctx, `
		SELECT node_id, COUNT(*), COALESCE(SUM(dwell_ms), 0),
		       AVG(ST_Y(location::geometry)) AS lat,
		       AVG(ST_X(location::geometry)) AS lng
		FROM walk_events
		WHERE scene_id = $1 AND event_type = 'dwell' AND node_id <> ''
		  AND occurred_at >= `+fromExpr+` AND occurred_at < `+toExpr+`
		GROUP BY node_id
		ORDER BY COUNT(*) DESC, node_id ASC`,
		sceneID, fromMs, toMs)
	if err != nil {
		return SceneAnalytics{}, fmt.Errorf("geo: analytics node heat: %w", mapPgError(err))
	}
	for heatRows.Next() {
		var cell NodeHeat
		if err := heatRows.Scan(&cell.NodeID, &cell.DwellCount,
			&cell.TotalDwellMs, &cell.Lat, &cell.Lng); err != nil {
			heatRows.Close()
			return SceneAnalytics{}, fmt.Errorf("geo: scan node heat: %w", err)
		}
		out.NodeHeat = append(out.NodeHeat, cell)
	}
	if err := heatRows.Err(); err != nil {
		return SceneAnalytics{}, fmt.Errorf("geo: analytics node heat rows: %w", err)
	}
	heatRows.Close()

	// Echo submission / moderation / retention within the window.
	err = s.pool.QueryRow(ctx, `
		SELECT COUNT(*),
		       COUNT(*) FILTER (WHERE moderation_status = 'approved'),
		       COUNT(*) FILTER (WHERE moderation_status = 'pending'),
		       COUNT(*) FILTER (WHERE moderation_status = 'rejected'),
		       COUNT(*) FILTER (WHERE visibility = 'public'),
		       COUNT(*) FILTER (WHERE visibility = 'private'),
		       COALESCE(SUM(play_count), 0),
		       COUNT(*) FILTER (WHERE moderation_status = 'approved'
		                          AND (expires_at IS NULL OR expires_at > now()))
		FROM echoes
		WHERE scene_id = $1 AND created_at >= `+fromExpr+` AND created_at < `+toExpr,
		sceneID, fromMs, toMs).Scan(&out.Echo.Submitted, &out.Echo.Approved,
		&out.Echo.Pending, &out.Echo.Rejected, &out.Echo.Public,
		&out.Echo.Private, &out.Echo.Plays, &out.Echo.Retained)
	if err != nil {
		return SceneAnalytics{}, fmt.Errorf("geo: analytics echoes: %w", mapPgError(err))
	}
	out.Echo.RetentionRate = Rate(out.Echo.Retained, out.Echo.Submitted)

	// Daily UTC series, zero-filled across the whole window.
	dailyRows, err := s.pool.Query(ctx, `
		WITH days AS (
		    SELECT generate_series(
		               date_trunc('day', `+fromExpr+` AT TIME ZONE 'UTC'),
		               date_trunc('day', (`+toExpr+` - interval '1 millisecond') AT TIME ZONE 'UTC'),
		               interval '1 day') AS day
		), counts AS (
		    SELECT date_trunc('day', started_at AT TIME ZONE 'UTC') AS day,
		           COUNT(*) AS started,
		           COUNT(*) FILTER (WHERE status = 'completed') AS completed
		    FROM walk_sessions
		    WHERE scene_id = $1 AND started_at >= `+fromExpr+` AND started_at < `+toExpr+`
		    GROUP BY 1
		)
		SELECT (EXTRACT(EPOCH FROM (days.day AT TIME ZONE 'UTC')) * 1000)::bigint AS day_start_ms,
		       COALESCE(counts.started, 0), COALESCE(counts.completed, 0)
		FROM days LEFT JOIN counts ON counts.day = days.day
		ORDER BY days.day ASC`,
		sceneID, fromMs, toMs)
	if err != nil {
		return SceneAnalytics{}, fmt.Errorf("geo: analytics daily: %w", mapPgError(err))
	}
	defer dailyRows.Close()
	for dailyRows.Next() {
		var cell DailyWalkCount
		if err := dailyRows.Scan(&cell.DayStartMs, &cell.Started, &cell.Completed); err != nil {
			return SceneAnalytics{}, fmt.Errorf("geo: scan daily: %w", err)
		}
		out.Daily = append(out.Daily, cell)
	}
	if err := dailyRows.Err(); err != nil {
		return SceneAnalytics{}, fmt.Errorf("geo: analytics daily rows: %w", err)
	}
	return out, nil
}
