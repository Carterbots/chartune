-- chartune initial schema: PostgreSQL 16 + PostGIS.
-- All coordinates are WGS-84 (SRID 4326). GEOGRAPHY (not GEOMETRY) so
-- distances are computed on the spheroid directly in meters.
-- ST_MakePoint takes (longitude, latitude) -- longitude first.

CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE TABLE IF NOT EXISTS scenes (
    id                 UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    creator_id         TEXT NOT NULL,
    title              TEXT NOT NULL,
    mode               TEXT NOT NULL DEFAULT 'site_specific'
                       CHECK (mode IN ('site_specific', 'relocatable', 'distributed')),
    status             TEXT NOT NULL DEFAULT 'draft'
                       CHECK (status IN ('draft', 'published', 'archived')),
    location           GEOGRAPHY(Point, 4326) NOT NULL,
    total_distance_m   DOUBLE PRECISION NOT NULL DEFAULT 0
                       CHECK (total_distance_m >= 0),
    price_cents        BIGINT NOT NULL DEFAULT 0 CHECK (price_cents >= 0),
    currency           CHAR(3) NOT NULL DEFAULT 'CNY',
    cover_object_key   TEXT NOT NULL DEFAULT '',
    package_object_key TEXT NOT NULL DEFAULT '',
    score_json         JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS scenes_location_gist
    ON scenes USING GIST (location);
CREATE INDEX IF NOT EXISTS scenes_status_idx
    ON scenes (status);
CREATE INDEX IF NOT EXISTS scenes_creator_idx
    ON scenes (creator_id);

CREATE TABLE IF NOT EXISTS sound_anchors (
    id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    scene_id   UUID NOT NULL REFERENCES scenes (id) ON DELETE CASCADE,
    node_id    TEXT NOT NULL,
    name       TEXT NOT NULL DEFAULT '',
    role       TEXT NOT NULL DEFAULT '',
    location   GEOGRAPHY(Point, 4326) NOT NULL,
    area       GEOGRAPHY(Polygon, 4326),
    radius_m   DOUBLE PRECISION NOT NULL DEFAULT 25 CHECK (radius_m > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (scene_id, node_id)
);

CREATE INDEX IF NOT EXISTS sound_anchors_location_gist
    ON sound_anchors USING GIST (location);
CREATE INDEX IF NOT EXISTS sound_anchors_area_gist
    ON sound_anchors USING GIST (area);
CREATE INDEX IF NOT EXISTS sound_anchors_scene_idx
    ON sound_anchors (scene_id);

CREATE TABLE IF NOT EXISTS echoes (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    scene_id          UUID NOT NULL REFERENCES scenes (id) ON DELETE CASCADE,
    anchor_id         UUID REFERENCES sound_anchors (id) ON DELETE SET NULL,
    user_id           TEXT NOT NULL,
    object_key        TEXT NOT NULL,
    duration_ms       INTEGER NOT NULL CHECK (duration_ms BETWEEN 1000 AND 10000),
    visibility        TEXT NOT NULL DEFAULT 'public'
                      CHECK (visibility IN ('public', 'private')),
    moderation_status TEXT NOT NULL DEFAULT 'pending'
                      CHECK (moderation_status IN ('pending', 'approved', 'rejected')),
    location          GEOGRAPHY(Point, 4326),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at        TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS echoes_scene_moderation_idx
    ON echoes (scene_id, moderation_status);
CREATE INDEX IF NOT EXISTS echoes_location_gist
    ON echoes USING GIST (location);
CREATE INDEX IF NOT EXISTS echoes_user_idx
    ON echoes (user_id);
