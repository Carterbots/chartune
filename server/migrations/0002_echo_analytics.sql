-- chartune migration 0002: Echo moderation/playback columns, Echo
-- reports, walk sessions/events for the creator spatial analytics
-- dashboard (completion rate, branch distribution, Echo retention).
-- Coordinates stay WGS-84 (SRID 4326), GEOGRAPHY so distances are in
-- meters; ST_MakePoint takes (longitude, latitude) -- longitude first.
-- All statements are idempotent so the file can be re-applied safely.

CREATE EXTENSION IF NOT EXISTS postgis;
CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- ---------------------------------------------------------------------
-- echoes: extend the table created in 0001_init.sql.
-- ---------------------------------------------------------------------
ALTER TABLE echoes ADD COLUMN IF NOT EXISTS node_id TEXT NOT NULL DEFAULT '';
ALTER TABLE echoes ADD COLUMN IF NOT EXISTS transcript TEXT NOT NULL DEFAULT '';
ALTER TABLE echoes ADD COLUMN IF NOT EXISTS moderation_reason TEXT NOT NULL DEFAULT '';
ALTER TABLE echoes ADD COLUMN IF NOT EXISTS moderated_by TEXT NOT NULL DEFAULT '';
ALTER TABLE echoes ADD COLUMN IF NOT EXISTS moderated_at TIMESTAMPTZ;
ALTER TABLE echoes ADD COLUMN IF NOT EXISTS featured BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE echoes ADD COLUMN IF NOT EXISTS play_count BIGINT NOT NULL DEFAULT 0
    CHECK (play_count >= 0);
ALTER TABLE echoes ADD COLUMN IF NOT EXISTS last_played_at TIMESTAMPTZ;
ALTER TABLE echoes ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT now();

-- One registered Echo per uploaded object; re-registering the same
-- object_key is a conflict (409), not a duplicate row.
CREATE UNIQUE INDEX IF NOT EXISTS echoes_object_key_unique
    ON echoes (object_key);
-- Visible-Echo pull: scene + moderation + visibility, featured first,
-- then least-played (fair rotation).
CREATE INDEX IF NOT EXISTS echoes_scene_visible_idx
    ON echoes (scene_id, moderation_status, visibility, featured DESC, play_count ASC, created_at ASC);
CREATE INDEX IF NOT EXISTS echoes_scene_node_idx
    ON echoes (scene_id, node_id);
CREATE INDEX IF NOT EXISTS echoes_expires_idx
    ON echoes (expires_at);
CREATE INDEX IF NOT EXISTS echoes_created_idx
    ON echoes (scene_id, created_at);

-- ---------------------------------------------------------------------
-- echo_reports: user reports against visible Echoes (content治理).
-- One open report per (echo, reporter); re-reporting updates it.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS echo_reports (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    echo_id     UUID NOT NULL REFERENCES echoes (id) ON DELETE CASCADE,
    reporter_id TEXT NOT NULL,
    reason      TEXT NOT NULL CHECK (char_length(btrim(reason)) BETWEEN 1 AND 1000),
    status      TEXT NOT NULL DEFAULT 'pending'
                CHECK (status IN ('pending', 'reviewed', 'dismissed')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (echo_id, reporter_id)
);

CREATE INDEX IF NOT EXISTS echo_reports_echo_idx
    ON echo_reports (echo_id, status);
CREATE INDEX IF NOT EXISTS echo_reports_created_idx
    ON echo_reports (created_at);

-- ---------------------------------------------------------------------
-- walk_sessions: one listener walk through one scene. Feeds the
-- completion rate (completed / started) and average duration/distance.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS walk_sessions (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    scene_id       UUID NOT NULL REFERENCES scenes (id) ON DELETE CASCADE,
    user_id        TEXT NOT NULL,
    status         TEXT NOT NULL DEFAULT 'started'
                   CHECK (status IN ('started', 'completed', 'abandoned')),
    started_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    ended_at       TIMESTAMPTZ,
    duration_ms    BIGINT NOT NULL DEFAULT 0 CHECK (duration_ms >= 0),
    distance_m     DOUBLE PRECISION NOT NULL DEFAULT 0 CHECK (distance_m >= 0),
    ending_node_id TEXT NOT NULL DEFAULT '',
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (ended_at IS NULL OR ended_at >= started_at),
    CHECK ((status = 'started' AND ended_at IS NULL)
        OR (status <> 'started' AND ended_at IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS walk_sessions_scene_started_idx
    ON walk_sessions (scene_id, started_at);
CREATE INDEX IF NOT EXISTS walk_sessions_scene_status_idx
    ON walk_sessions (scene_id, status, started_at);
CREATE INDEX IF NOT EXISTS walk_sessions_user_idx
    ON walk_sessions (user_id, started_at);

-- ---------------------------------------------------------------------
-- walk_events: batched client events inside a walk session. Feeds
-- branch distribution (branch_choice), weather trigger counts
-- (weather_trigger) and the dwell node heat map (dwell).
-- location is nullable: not every event carries a GPS fix.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS walk_events (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    session_id   UUID NOT NULL REFERENCES walk_sessions (id) ON DELETE CASCADE,
    scene_id     UUID NOT NULL REFERENCES scenes (id) ON DELETE CASCADE,
    event_type   TEXT NOT NULL CHECK (event_type IN (
                     'node_enter', 'node_exit', 'dwell',
                     'branch_choice', 'weather_trigger',
                     'echo_played', 'echo_recorded',
                     'rendezvous', 'off_route', 'route_recovered',
                     'segment_change', 'ending_reached')),
    node_id      TEXT NOT NULL DEFAULT '',
    choice_id    TEXT NOT NULL DEFAULT '',
    weather_code INTEGER CHECK (weather_code IS NULL OR weather_code >= 0),
    dwell_ms     BIGINT NOT NULL DEFAULT 0 CHECK (dwell_ms >= 0),
    location     GEOGRAPHY(Point, 4326),
    occurred_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (event_type <> 'branch_choice' OR char_length(btrim(choice_id)) > 0),
    CHECK (event_type <> 'weather_trigger' OR weather_code IS NOT NULL)
);

CREATE INDEX IF NOT EXISTS walk_events_session_idx
    ON walk_events (session_id, occurred_at);
CREATE INDEX IF NOT EXISTS walk_events_scene_type_time_idx
    ON walk_events (scene_id, event_type, occurred_at);
-- Branch distribution aggregation: scene + node + choice.
CREATE INDEX IF NOT EXISTS walk_events_branch_idx
    ON walk_events (scene_id, node_id, choice_id)
    WHERE event_type = 'branch_choice';
CREATE INDEX IF NOT EXISTS walk_events_location_gist
    ON walk_events USING GIST (location);
