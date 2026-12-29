// Package ws implements the multiplayer sync service: clients connect
// to /ws/sync?room_id=<id>&token=<jwt>, stream peer_state JSON
// (WGS-84 lat/lng, heading degrees, UTC millisecond timestamps), and
// receive roommates' states. Cross-node fan-out goes through Redis
// Pub/Sub on room:{room_id}; positions live only in memory and are
// never persisted.
package ws

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"math"
	"net/http"
	"regexp"
	"sync"
	"sync/atomic"
	"time"

	"github.com/redis/go-redis/v9"
	"nhooyr.io/websocket"
)

const (
	pingInterval  = 20 * time.Second
	pingTimeout   = 40 * time.Second // disconnect well within 60s of silence
	writeTimeout  = 10 * time.Second
	maxMessageLen = 4096
	sendBuffer    = 64
	// Peer clocks may skew; accept timestamps within this window.
	maxClockSkewMs = 10 * 60 * 1000
)

var roomIDPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$`)

// PeerState is the only client-to-server message type.
type PeerState struct {
	Type        string  `json:"type"`
	UserID      string  `json:"user_id"`
	Lat         float64 `json:"lat"`
	Lng         float64 `json:"lng"`
	Heading     float64 `json:"heading"`
	TimestampMs int64   `json:"timestamp_ms"`
}

// Validate checks message shape and ranges against server time.
func (p PeerState) Validate(nowMs int64) error {
	if p.Type != "peer_state" {
		return errors.New("ws: type must be peer_state")
	}
	if p.UserID == "" || len(p.UserID) > 128 {
		return errors.New("ws: user_id is required (max 128 chars)")
	}
	if math.IsNaN(p.Lat) || math.IsNaN(p.Lng) || math.IsNaN(p.Heading) {
		return errors.New("ws: lat/lng/heading must be numbers")
	}
	if p.Lat < -90 || p.Lat > 90 {
		return errors.New("ws: lat out of range [-90, 90]")
	}
	if p.Lng < -180 || p.Lng > 180 {
		return errors.New("ws: lng out of range [-180, 180]")
	}
	if p.Heading < 0 || p.Heading >= 360 {
		return errors.New("ws: heading out of range [0, 360)")
	}
	if p.TimestampMs <= 0 || abs64(nowMs-p.TimestampMs) > maxClockSkewMs {
		return errors.New("ws: timestamp_ms outside accepted clock window")
	}
	return nil
}

func abs64(v int64) int64 {
	if v < 0 {
		return -v
	}
	return v
}

// Config carries Redis and auth settings from cmd/sync environment.
type Config struct {
	RedisAddr      string
	RedisPassword  string
	RedisDB        int
	JWTSecret      string
	AllowedOrigins []string // websocket OriginPatterns; empty = same-origin
}

// envelope wraps a peer_state payload for Redis fan-out so the
// originating connection can be excluded from its own broadcast.
type envelope struct {
	SenderID string          `json:"sender_id"`
	Payload  json.RawMessage `json:"payload"`
}

type room struct {
	clients map[*client]struct{}
	pubsub  *redis.PubSub
	cancel  context.CancelFunc
}

type client struct {
	id     string
	userID string
	roomID string
	conn   *websocket.Conn
	send   chan []byte
	done   chan struct{}
	server *Server
	once   sync.Once
}

// Server owns rooms on this node and their Redis subscriptions.
type Server struct {
	cfg    Config
	redis  *redis.Client
	logger *slog.Logger

	mu         sync.Mutex
	rooms      map[string]*room
	instanceID string
	seq        atomic.Uint64
}

// Redis broadcasts reach every server, including nodes with the same local sequence.
func (s *Server) nextConnectionID() string {
	return fmt.Sprintf("%s/%d", s.instanceID, s.seq.Add(1))
}

// New builds the sync server. JWTSecret is required.
func New(cfg Config, logger *slog.Logger) (*Server, error) {
	if cfg.JWTSecret == "" {
		return nil, errors.New("ws: JWT_SECRET is required")
	}
	if logger == nil {
		logger = slog.Default()
	}
	var instanceID [16]byte
	if _, err := rand.Read(instanceID[:]); err != nil {
		return nil, fmt.Errorf("ws: generate instance ID: %w", err)
	}
	return &Server{
		instanceID: hex.EncodeToString(instanceID[:]),
		cfg:        cfg,
		redis: redis.NewClient(&redis.Options{
			Addr:     cfg.RedisAddr,
			Password: cfg.RedisPassword,
			DB:       cfg.RedisDB,
		}),
		logger: logger,
		rooms:  make(map[string]*room),
	}, nil
}

// Ping verifies Redis reachability (health checks).
func (s *Server) Ping(ctx context.Context) error {
	return s.redis.Ping(ctx).Err()
}

// Close drops every client, room subscription and the Redis client.
func (s *Server) Close() error {
	s.mu.Lock()
	rooms := s.rooms
	s.rooms = make(map[string]*room)
	s.mu.Unlock()
	for _, r := range rooms {
		r.cancel()
		_ = r.pubsub.Close()
		for c := range r.clients {
			c.shutdown()
		}
	}
	return s.redis.Close()
}

// ServeHTTP handles GET /ws/sync?room_id=<id>&token=<jwt>.
func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	roomID := r.URL.Query().Get("room_id")
	if !roomIDPattern.MatchString(roomID) {
		http.Error(w, "invalid room_id", http.StatusBadRequest)
		return
	}
	claims, err := VerifyHS256(r.URL.Query().Get("token"), s.cfg.JWTSecret, time.Now())
	if err != nil {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	if claims.RoomID != "" && claims.RoomID != roomID {
		http.Error(w, "token is for a different room", http.StatusForbidden)
		return
	}
	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		OriginPatterns: s.cfg.AllowedOrigins,
	})
	if err != nil {
		s.logger.Debug("ws accept failed", "room_id", roomID, "error", err)
		return
	}
	conn.SetReadLimit(maxMessageLen)
	c := &client{
		id:     s.nextConnectionID(),
		userID: claims.EffectiveUserID(),
		roomID: roomID,
		conn:   conn,
		send:   make(chan []byte, sendBuffer),
		done:   make(chan struct{}),
		server: s,
	}
	if err := s.register(c); err != nil {
		s.logger.Error("ws register failed", "room_id", roomID, "error", err)
		_ = conn.Close(websocket.StatusInternalError, "room unavailable")
		return
	}
	go c.writePump()
	go c.pingPump()
	c.readPump() // blocks until disconnect
	s.unregister(c)
	c.shutdown()
}

func (s *Server) register(c *client) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	r, ok := s.rooms[c.roomID]
	if !ok {
		ctx, cancel := context.WithCancel(context.Background())
		pubsub := s.redis.Subscribe(ctx, "room:"+c.roomID)
		if _, err := pubsub.Receive(ctx); err != nil {
			cancel()
			_ = pubsub.Close()
			return fmt.Errorf("subscribe room: %w", err)
		}
		r = &room{clients: make(map[*client]struct{}), pubsub: pubsub, cancel: cancel}
		s.rooms[c.roomID] = r
		go s.roomPump(ctx, c.roomID, pubsub)
	}
	r.clients[c] = struct{}{}
	return nil
}

func (s *Server) unregister(c *client) {
	s.mu.Lock()
	defer s.mu.Unlock()
	r, ok := s.rooms[c.roomID]
	if !ok {
		return
	}
	delete(r.clients, c)
	if len(r.clients) == 0 {
		r.cancel()
		_ = r.pubsub.Close()
		delete(s.rooms, c.roomID)
	}
}

// roomPump forwards Redis messages to local room members, excluding
// the connection that produced them.
func (s *Server) roomPump(ctx context.Context, roomID string, pubsub *redis.PubSub) {
	channel := pubsub.Channel()
	for {
		select {
		case <-ctx.Done():
			return
		case message, ok := <-channel:
			if !ok {
				return
			}
			var env envelope
			if err := json.Unmarshal([]byte(message.Payload), &env); err != nil {
				continue
			}
			s.mu.Lock()
			targets := make([]*client, 0)
			if r, exists := s.rooms[roomID]; exists {
				for c := range r.clients {
					if c.id != env.SenderID {
						targets = append(targets, c)
					}
				}
			}
			s.mu.Unlock()
			for _, c := range targets {
				select {
				case c.send <- env.Payload:
				default:
					// Slow consumer: drop the connection rather
					// than stall the room. Positions are ephemeral;
					// the next update supersedes this one.
					c.shutdown()
				}
			}
		}
	}
}

func (c *client) shutdown() {
	c.once.Do(func() {
		close(c.done)
		_ = c.conn.Close(websocket.StatusNormalClosure, "")
	})
}

// readPump validates peer_state messages and publishes them to Redis.
// The authenticated user_id always wins over the claimed one.
func (c *client) readPump() {
	ctx := context.Background()
	for {
		msgType, data, err := c.conn.Read(ctx)
		if err != nil {
			return
		}
		if msgType != websocket.MessageText {
			continue
		}
		var state PeerState
		decoder := json.NewDecoder(bytes.NewReader(data))
		decoder.DisallowUnknownFields()
		if err := decoder.Decode(&state); err != nil {
			continue
		}
		state.UserID = c.userID
		if err := state.Validate(time.Now().UnixMilli()); err != nil {
			continue
		}
		payload, err := json.Marshal(state)
		if err != nil {
			continue
		}
		env, err := json.Marshal(envelope{SenderID: c.id, Payload: payload})
		if err != nil {
			continue
		}
		publishCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
		err = c.server.redis.Publish(publishCtx, "room:"+c.roomID, env).Err()
		cancel()
		if err != nil {
			c.server.logger.Error("ws publish failed",
				"room_id", c.roomID, "error", err)
			return
		}
	}
}

// writePump is the only writer on the connection.
func (c *client) writePump() {
	for {
		select {
		case <-c.done:
			return
		case payload := <-c.send:
			ctx, cancel := context.WithTimeout(context.Background(), writeTimeout)
			err := c.conn.Write(ctx, websocket.MessageText, payload)
			cancel()
			if err != nil {
				c.shutdown()
				return
			}
		}
	}
}

// pingPump sends a ping every 20s; a peer that does not pong within
// the timeout is disconnected (60s silence budget per SPEC 5.2).
func (c *client) pingPump() {
	ticker := time.NewTicker(pingInterval)
	defer ticker.Stop()
	for {
		select {
		case <-c.done:
			return
		case <-ticker.C:
			ctx, cancel := context.WithTimeout(context.Background(), pingTimeout)
			err := c.conn.Ping(ctx)
			cancel()
			if err != nil {
				c.shutdown()
				return
			}
		}
	}
}
