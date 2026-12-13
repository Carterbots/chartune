// Command sync is the chartune multiplayer sync service. Clients
// connect to /ws/sync?room_id=<id>&token=<jwt> and exchange
// peer_state JSON; fan-out across nodes goes through Redis Pub/Sub.
// Positions are ephemeral (memory only, never persisted).
package main

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/go-chi/chi/v5"
	"github.com/go-chi/chi/v5/middleware"

	"github.com/Carterbots/chartune/server/internal/ws"
)

type config struct {
	addr           string
	redisAddr      string
	redisPassword  string
	redisDB        int
	jwtSecret      string
	allowedOrigins []string
}

func loadConfig() config {
	redisDB, _ := strconv.Atoi(envOr("REDIS_DB", "0"))
	var origins []string
	for _, origin := range strings.Split(os.Getenv("WS_ALLOWED_ORIGINS"), ",") {
		if trimmed := strings.TrimSpace(origin); trimmed != "" {
			origins = append(origins, trimmed)
		}
	}
	return config{
		addr:           envOr("SYNC_ADDR", ":8081"),
		redisAddr:      envOr("REDIS_ADDR", "localhost:6379"),
		redisPassword:  os.Getenv("REDIS_PASSWORD"),
		redisDB:        redisDB,
		jwtSecret:      os.Getenv("JWT_SECRET"),
		allowedOrigins: origins,
	}
}

func envOr(key, fallback string) string {
	if value := os.Getenv(key); value != "" {
		return value
	}
	return fallback
}

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	cfg := loadConfig()
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	syncServer, err := ws.New(ws.Config{
		RedisAddr:      cfg.redisAddr,
		RedisPassword:  cfg.redisPassword,
		RedisDB:        cfg.redisDB,
		JWTSecret:      cfg.jwtSecret,
		AllowedOrigins: cfg.allowedOrigins,
	}, logger)
	if err != nil {
		logger.Error("sync init failed", "error", err)
		os.Exit(1)
	}
	defer syncServer.Close()

	router := chi.NewRouter()
	router.Use(middleware.RequestID)
	router.Use(middleware.RealIP)
	router.Use(middleware.Recoverer)
	router.Get("/healthz", func(w http.ResponseWriter, r *http.Request) {
		pingCtx, cancel := context.WithTimeout(r.Context(), 3*time.Second)
		defer cancel()
		status := http.StatusOK
		redisStatus := "ok"
		if err := syncServer.Ping(pingCtx); err != nil {
			status = http.StatusServiceUnavailable
			redisStatus = "error"
		}
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(status)
		_ = json.NewEncoder(w).Encode(map[string]any{
			"status":       map[bool]string{true: "ok", false: "degraded"}[status == http.StatusOK],
			"checks":       map[string]string{"redis": redisStatus},
			"timestamp_ms": time.Now().UnixMilli(),
		})
	})
	router.Get("/ws/sync", syncServer.ServeHTTP)

	httpServer := &http.Server{
		Addr:              cfg.addr,
		Handler:           router,
		ReadHeaderTimeout: 5 * time.Second,
		IdleTimeout:       60 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		logger.Info("sync listening", "addr", cfg.addr)
		errCh <- httpServer.ListenAndServe()
	}()

	select {
	case <-ctx.Done():
		logger.Info("sync shutting down")
	case err := <-errCh:
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			logger.Error("sync server failed", "error", err)
			os.Exit(1)
		}
		return
	}
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := httpServer.Shutdown(shutdownCtx); err != nil {
		logger.Error("sync graceful shutdown failed", "error", err)
		os.Exit(1)
	}
}
