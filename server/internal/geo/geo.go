// Package geo holds the PostGIS queries for chartune scenes and sound
// anchors. Coordinates are WGS-84 everywhere; JSON fields are always
// explicitly named lat/lng, and PostGIS points are always built as
// ST_MakePoint(longitude, latitude) -- longitude first. Distances are
// meters (GEOGRAPHY), timestamps are UTC Unix milliseconds.
package geo

import (
	"context"
	"errors"
	"fmt"
	"math"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

// ErrInvalidCoordinates is returned for out-of-range lat/lng input.
var ErrInvalidCoordinates = errors.New("geo: latitude/longitude out of range")

// ValidateLatLng checks WGS-84 coordinate ranges.
func ValidateLatLng(lat, lng float64) error {
	if math.IsNaN(lat) || math.IsNaN(lng) || math.IsInf(lat, 0) || math.IsInf(lng, 0) {
		return ErrInvalidCoordinates
	}
	if lat < -90 || lat > 90 || lng < -180 || lng > 180 {
		return ErrInvalidCoordinates
	}
	return nil
}

// Scene is a published spatial-music work anchored at a point.
type Scene struct {
	ID               string  `json:"id"`
	CreatorID        string  `json:"creator_id"`
	Title            string  `json:"title"`
	Mode             string  `json:"mode"`
	Status           string  `json:"status"`
	Lat              float64 `json:"lat"`
	Lng              float64 `json:"lng"`
	DistanceM        float64 `json:"distance_m"`
	TotalDistanceM   float64 `json:"total_distance_m"`
	PriceCents       int64   `json:"price_cents"`
	Currency         string  `json:"currency"`
	CoverObjectKey   string  `json:"cover_object_key"`
	PackageObjectKey string  `json:"package_object_key"`
	CreatedAtMs      int64   `json:"created_at_ms"`
	UpdatedAtMs      int64   `json:"updated_at_ms"`
}

// Anchor is one route node / geofence of a scene.
type Anchor struct {
	ID          string  `json:"id"`
	SceneID     string  `json:"scene_id"`
	NodeID      string  `json:"node_id"`
	Name        string  `json:"name"`
	Role        string  `json:"role"`
	Lat         float64 `json:"lat"`
	Lng         float64 `json:"lng"`
	RadiusM     float64 `json:"radius_m"`
	CreatedAtMs int64   `json:"created_at_ms"`
}

// Store wraps a pgx connection pool. Explicit SQL only; no ORM.
type Store struct {
	pool *pgxpool.Pool
}

// New connects to PostgreSQL using a DSN such as
// postgres://user:pass@host:5432/chartune?sslmode=disable
func New(ctx context.Context, dsn string) (*Store, error) {
	if dsn == "" {
		return nil, errors.New("geo: DATABASE_URL is required")
	}
	cfg, err := pgxpool.ParseConfig(dsn)
	if err != nil {
		return nil, fmt.Errorf("geo: parse DATABASE_URL: %w", err)
	}
	cfg.MaxConns = 20
	cfg.MinConns = 2
	cfg.MaxConnLifetime = time.Hour
	cfg.MaxConnIdleTime = 10 * time.Minute
	pool, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		return nil, fmt.Errorf("geo: connect: %w", err)
	}
	pingCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	if err := pool.Ping(pingCtx); err != nil {
		pool.Close()
		return nil, fmt.Errorf("geo: ping: %w", err)
	}
	return &Store{pool: pool}, nil
}

// Close releases the connection pool.
func (s *Store) Close() { s.pool.Close() }

// Ping verifies database reachability (health checks).
func (s *Store) Ping(ctx context.Context) error { return s.pool.Ping(ctx) }

// NearbyScenes returns published scenes within radiusM meters of the
// WGS-84 point (lat, lng), nearest first.
func (s *Store) NearbyScenes(ctx context.Context, lat, lng, radiusM float64, limit int) ([]Scene, error) {
	if err := ValidateLatLng(lat, lng); err != nil {
		return nil, err
	}
	if radiusM <= 0 {
		return nil, errors.New("geo: radius_m must be positive")
	}
	if limit <= 0 {
		limit = 50
	}
	if limit > 200 {
		limit = 200
	}
	// $1 = longitude, $2 = latitude, $3 = radius in meters.
	const query = `
		SELECT id::text, creator_id, title, mode, status,
		       ST_Y(location::geometry) AS lat,
		       ST_X(location::geometry) AS lng,
		       ST_Distance(location,
		           ST_SetSRID(ST_MakePoint($1, $2), 4326)::geography) AS distance_m,
		       total_distance_m, price_cents, currency,
		       cover_object_key, package_object_key,
		       (EXTRACT(EPOCH FROM created_at) * 1000)::bigint AS created_at_ms,
		       (EXTRACT(EPOCH FROM updated_at) * 1000)::bigint AS updated_at_ms
		FROM scenes
		WHERE status = 'published'
		  AND ST_DWithin(location,
		      ST_SetSRID(ST_MakePoint($1, $2), 4326)::geography, $3)
		ORDER BY distance_m ASC
		LIMIT $4`
	rows, err := s.pool.Query(ctx, query, lng, lat, radiusM, limit)
	if err != nil {
		return nil, fmt.Errorf("geo: nearby scenes: %w", err)
	}
	defer rows.Close()
	scenes := make([]Scene, 0)
	for rows.Next() {
		var sc Scene
		if err := rows.Scan(&sc.ID, &sc.CreatorID, &sc.Title, &sc.Mode,
			&sc.Status, &sc.Lat, &sc.Lng, &sc.DistanceM, &sc.TotalDistanceM,
			&sc.PriceCents, &sc.Currency, &sc.CoverObjectKey,
			&sc.PackageObjectKey, &sc.CreatedAtMs, &sc.UpdatedAtMs); err != nil {
			return nil, fmt.Errorf("geo: scan scene: %w", err)
		}
		scenes = append(scenes, sc)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("geo: nearby scenes rows: %w", err)
	}
	return scenes, nil
}

// CreateAnchor inserts one sound anchor. The point is built as
// ST_MakePoint(lng, lat); the returned anchor carries the stored
// WGS-84 coordinates read back from PostGIS.
func (s *Store) CreateAnchor(ctx context.Context, anchor Anchor) (Anchor, error) {
	if err := ValidateLatLng(anchor.Lat, anchor.Lng); err != nil {
		return Anchor{}, err
	}
	if anchor.SceneID == "" || anchor.NodeID == "" {
		return Anchor{}, errors.New("geo: scene_id and node_id are required")
	}
	if anchor.RadiusM <= 0 || anchor.RadiusM > 1000 {
		return Anchor{}, errors.New("geo: radius_m must be in (0, 1000]")
	}
	// $5 = longitude, $6 = latitude.
	const query = `
		INSERT INTO sound_anchors (scene_id, node_id, name, role, location, radius_m)
		VALUES ($1, $2, $3, $4,
		        ST_SetSRID(ST_MakePoint($5, $6), 4326)::geography, $7)
		RETURNING id::text, scene_id::text, node_id, name, role,
		          ST_Y(location::geometry) AS lat,
		          ST_X(location::geometry) AS lng,
		          radius_m,
		          (EXTRACT(EPOCH FROM created_at) * 1000)::bigint AS created_at_ms`
	var created Anchor
	err := s.pool.QueryRow(ctx, query, anchor.SceneID, anchor.NodeID,
		anchor.Name, anchor.Role, anchor.Lng, anchor.Lat, anchor.RadiusM).
		Scan(&created.ID, &created.SceneID, &created.NodeID, &created.Name,
			&created.Role, &created.Lat, &created.Lng, &created.RadiusM,
			&created.CreatedAtMs)
	if err != nil {
		return Anchor{}, fmt.Errorf("geo: create anchor: %w", err)
	}
	return created, nil
}
