// Command api is the chartune REST backend: PostGIS nearby-scene
// queries, the weather proxy/cache, and S3 presigning. Audio bytes
// never pass through this process. All coordinates are WGS-84 with
// explicit lat/lng JSON fields; timestamps are UTC Unix milliseconds.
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

	"github.com/Carterbots/chartune/server/internal/geo"
	"github.com/Carterbots/chartune/server/internal/storage"
	"github.com/Carterbots/chartune/server/internal/weather"
)

type config struct {
	addr              string
	databaseURL       string
	redisAddr         string
	redisPassword     string
	redisDB           int
	qweatherAPIKey    string
	qweatherHost      string
	openWeatherAPIKey string
	s3Endpoint        string
	s3Region          string
	s3Bucket          string
	s3AccessKeyID     string
	s3SecretAccessKey string
	s3UsePathStyle    bool
	cdnBaseURL        string
	jwtSecret         string
}

func loadConfig() config {
	redisDB, _ := strconv.Atoi(envOr("REDIS_DB", "0"))
	return config{
		addr:              envOr("API_ADDR", ":8080"),
		databaseURL:       os.Getenv("DATABASE_URL"),
		redisAddr:         envOr("REDIS_ADDR", "localhost:6379"),
		redisPassword:     os.Getenv("REDIS_PASSWORD"),
		redisDB:           redisDB,
		qweatherAPIKey:    os.Getenv("QWEATHER_API_KEY"),
		qweatherHost:      os.Getenv("QWEATHER_HOST"),
		openWeatherAPIKey: os.Getenv("OPENWEATHER_API_KEY"),
		s3Endpoint:        os.Getenv("S3_ENDPOINT"),
		s3Region:          os.Getenv("S3_REGION"),
		s3Bucket:          os.Getenv("S3_BUCKET"),
		s3AccessKeyID:     os.Getenv("S3_ACCESS_KEY_ID"),
		s3SecretAccessKey: os.Getenv("S3_SECRET_ACCESS_KEY"),
		s3UsePathStyle:    envBool("S3_USE_PATH_STYLE"),
		cdnBaseURL:        os.Getenv("CDN_BASE_URL"),
		jwtSecret:         os.Getenv("JWT_SECRET"),
	}
}

func envOr(key, fallback string) string {
	if value := os.Getenv(key); value != "" {
		return value
	}
	return fallback
}

func envBool(key string) bool {
	value, err := strconv.ParseBool(os.Getenv(key))
	return err == nil && value
}

type apiServer struct {
	geo       *geo.Store
	weather   *weather.Service
	storage   *storage.Service
	logger    *slog.Logger
	jwtSecret string
}

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	cfg := loadConfig()
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	geoStore, err := geo.New(ctx, cfg.databaseURL)
	if err != nil {
		logger.Error("geo init failed", "error", err)
		os.Exit(1)
	}
	defer geoStore.Close()

	weatherService := weather.New(weather.Config{
		RedisAddr:         cfg.redisAddr,
		RedisPassword:     cfg.redisPassword,
		RedisDB:           cfg.redisDB,
		QWeatherAPIKey:    cfg.qweatherAPIKey,
		QWeatherHost:      cfg.qweatherHost,
		OpenWeatherAPIKey: cfg.openWeatherAPIKey,
	})
	defer weatherService.Close()

	storageService, err := storage.New(ctx, storage.Config{
		Endpoint:        cfg.s3Endpoint,
		Region:          cfg.s3Region,
		Bucket:          cfg.s3Bucket,
		AccessKeyID:     cfg.s3AccessKeyID,
		SecretAccessKey: cfg.s3SecretAccessKey,
		UsePathStyle:    cfg.s3UsePathStyle,
		CDNBaseURL:      cfg.cdnBaseURL,
	})
	if err != nil {
		logger.Error("storage init failed", "error", err)
		os.Exit(1)
	}

	server := &apiServer{
		geo:       geoStore,
		weather:   weatherService,
		storage:   storageService,
		logger:    logger,
		jwtSecret: cfg.jwtSecret,
	}
	if cfg.jwtSecret == "" {
		logger.Warn("JWT_SECRET is not set; Echo/analytics endpoints will answer 503")
	}
	httpServer := &http.Server{
		Addr:              cfg.addr,
		Handler:           server.routes(),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		WriteTimeout:      30 * time.Second,
		IdleTimeout:       60 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		logger.Info("api listening", "addr", cfg.addr)
		errCh <- httpServer.ListenAndServe()
	}()

	select {
	case <-ctx.Done():
		logger.Info("api shutting down")
	case err := <-errCh:
		if err != nil && !errors.Is(err, http.ErrServerClosed) {
			logger.Error("api server failed", "error", err)
			os.Exit(1)
		}
		return
	}
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := httpServer.Shutdown(shutdownCtx); err != nil {
		logger.Error("api graceful shutdown failed", "error", err)
		os.Exit(1)
	}
}

func (s *apiServer) routes() http.Handler {
	router := chi.NewRouter()
	router.Use(middleware.RequestID)
	router.Use(middleware.RealIP)
	router.Use(middleware.Recoverer)
	router.Use(middleware.Timeout(30 * time.Second))

	router.Get("/healthz", s.handleHealth)
	router.Route("/api/v1", func(r chi.Router) {
		r.Get("/weather", s.handleWeather)
		r.Get("/scenes/nearby", s.handleNearbyScenes)
		r.Post("/anchors", s.handleCreateAnchor)
		r.Post("/storage/presign-put", s.handlePresignPut)
		r.Get("/storage/download-url", s.handleDownloadURL)

		// Authenticated Echo, walk-session and creator-analytics
		// endpoints (Bearer HS256 JWT; see auth.go).
		r.Group(func(r chi.Router) {
			r.Use(s.requireAuth)
			r.Post("/echoes/upload-url", s.handleEchoUploadURL)
			r.Post("/echoes", s.handleCreateEcho)
			r.Get("/scenes/{sceneID}/echoes", s.handleListSceneEchoes)
			r.Post("/echoes/{echoID}/play", s.handlePlayEcho)
			r.Post("/echoes/{echoID}/report", s.handleReportEcho)
			r.Delete("/echoes/{echoID}", s.handleDeleteEcho)
			r.Post("/echoes/{echoID}/feature", s.handleFeatureEcho)
			r.Get("/moderation/echoes", s.handleListModerationEchoes)
			r.Post("/moderation/echoes/{echoID}", s.handleModerateEcho)
			r.Post("/walk-sessions", s.handleCreateWalkSession)
			r.Post("/walk-sessions/{sessionID}/events", s.handleAddWalkEvents)
			r.Post("/walk-sessions/{sessionID}/finish", s.handleFinishWalkSession)
			r.Get("/creator/scenes/{sceneID}/analytics", s.handleSceneAnalytics)
		})
	})
	return router
}

func (s *apiServer) handleHealth(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 3*time.Second)
	defer cancel()
	status := http.StatusOK
	checks := map[string]string{"database": "ok", "redis": "ok"}
	if err := s.geo.Ping(ctx); err != nil {
		status = http.StatusServiceUnavailable
		checks["database"] = "error"
	}
	if err := s.weather.Ping(ctx); err != nil {
		status = http.StatusServiceUnavailable
		checks["redis"] = "error"
	}
	writeJSON(w, status, map[string]any{
		"status":       map[bool]string{true: "ok", false: "degraded"}[status == http.StatusOK],
		"checks":       checks,
		"timestamp_ms": time.Now().UnixMilli(),
	})
}

// GET /api/v1/weather?lat=31.23&lng=121.47&region=CN|GLOBAL
func (s *apiServer) handleWeather(w http.ResponseWriter, r *http.Request) {
	lat, lng, err := parseLatLng(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	region := r.URL.Query().Get("region")
	if region == "" {
		region = weather.RegionGlobal
	}
	report, err := s.weather.Get(r.Context(), lat, lng, region)
	if err != nil {
		switch {
		case errors.Is(err, weather.ErrInvalidRegion):
			writeError(w, http.StatusBadRequest, err.Error())
		case errors.Is(err, weather.ErrMissingAPIKey):
			s.logger.Error("weather provider key missing", "region", region)
			writeError(w, http.StatusServiceUnavailable, "weather provider not configured")
		default:
			s.logger.Error("weather fetch failed", "error", err)
			writeError(w, http.StatusBadGateway, "weather provider unavailable")
		}
		return
	}
	writeJSON(w, http.StatusOK, report)
}

// GET /api/v1/scenes/nearby?lat=31.23&lng=121.47&radius_m=2000&limit=50
func (s *apiServer) handleNearbyScenes(w http.ResponseWriter, r *http.Request) {
	lat, lng, err := parseLatLng(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	radiusM := queryFloat(r, "radius_m", 2000)
	if radiusM <= 0 || radiusM > 50000 {
		writeError(w, http.StatusBadRequest, "radius_m must be in (0, 50000]")
		return
	}
	limit := queryInt(r, "limit", 50)
	scenes, err := s.geo.NearbyScenes(r.Context(), lat, lng, radiusM, limit)
	if err != nil {
		s.logger.Error("nearby scenes failed", "error", err)
		writeError(w, http.StatusInternalServerError, "nearby scenes query failed")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"scenes":       scenes,
		"timestamp_ms": time.Now().UnixMilli(),
	})
}

type createAnchorRequest struct {
	SceneID string  `json:"scene_id"`
	NodeID  string  `json:"node_id"`
	Name    string  `json:"name"`
	Role    string  `json:"role"`
	Lat     float64 `json:"lat"`
	Lng     float64 `json:"lng"`
	RadiusM float64 `json:"radius_m"`
}

// POST /api/v1/anchors
func (s *apiServer) handleCreateAnchor(w http.ResponseWriter, r *http.Request) {
	var req createAnchorRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if req.RadiusM == 0 {
		req.RadiusM = 25
	}
	anchor, err := s.geo.CreateAnchor(r.Context(), geo.Anchor{
		SceneID: req.SceneID,
		NodeID:  req.NodeID,
		Name:    req.Name,
		Role:    req.Role,
		Lat:     req.Lat,
		Lng:     req.Lng,
		RadiusM: req.RadiusM,
	})
	if err != nil {
		if errors.Is(err, geo.ErrInvalidCoordinates) ||
			strings.Contains(err.Error(), "required") ||
			strings.Contains(err.Error(), "radius_m") {
			writeError(w, http.StatusBadRequest, err.Error())
			return
		}
		s.logger.Error("create anchor failed", "error", err)
		writeError(w, http.StatusInternalServerError, "create anchor failed")
		return
	}
	writeJSON(w, http.StatusCreated, anchor)
}

type presignPutRequest struct {
	ObjectKey        string `json:"object_key"`
	ContentType      string `json:"content_type"`
	ExpiresInSeconds int64  `json:"expires_in_seconds"`
}

// POST /api/v1/storage/presign-put -- client then PUTs directly to S3.
func (s *apiServer) handlePresignPut(w http.ResponseWriter, r *http.Request) {
	var req presignPutRequest
	if err := decodeJSON(w, r, &req); err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	expires := time.Duration(req.ExpiresInSeconds) * time.Second
	uploadURL, expiresAtMs, err := s.storage.PresignPut(
		r.Context(), req.ObjectKey, req.ContentType, expires)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	downloadURL, _ := s.storage.DownloadURL(req.ObjectKey)
	writeJSON(w, http.StatusOK, map[string]any{
		"object_key":    req.ObjectKey,
		"upload_url":    uploadURL,
		"download_url":  downloadURL,
		"expires_at_ms": expiresAtMs,
	})
}

// GET /api/v1/storage/download-url?object_key=scenes/x/package.ctune
func (s *apiServer) handleDownloadURL(w http.ResponseWriter, r *http.Request) {
	objectKey := r.URL.Query().Get("object_key")
	downloadURL, err := s.storage.DownloadURL(objectKey)
	if err != nil {
		writeError(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"object_key":   objectKey,
		"download_url": downloadURL,
		"timestamp_ms": time.Now().UnixMilli(),
	})
}

func parseLatLng(r *http.Request) (float64, float64, error) {
	latText := r.URL.Query().Get("lat")
	lngText := r.URL.Query().Get("lng")
	if latText == "" || lngText == "" {
		return 0, 0, errors.New("lat and lng query parameters are required (WGS-84)")
	}
	lat, err := strconv.ParseFloat(latText, 64)
	if err != nil {
		return 0, 0, errors.New("lat must be a number")
	}
	lng, err := strconv.ParseFloat(lngText, 64)
	if err != nil {
		return 0, 0, errors.New("lng must be a number")
	}
	if err := geo.ValidateLatLng(lat, lng); err != nil {
		return 0, 0, err
	}
	return lat, lng, nil
}

func queryFloat(r *http.Request, key string, fallback float64) float64 {
	value, err := strconv.ParseFloat(r.URL.Query().Get(key), 64)
	if err != nil {
		return fallback
	}
	return value
}

func queryInt(r *http.Request, key string, fallback int) int {
	value, err := strconv.Atoi(r.URL.Query().Get(key))
	if err != nil {
		return fallback
	}
	return value
}

func decodeJSON(w http.ResponseWriter, r *http.Request, out any) error {
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(out); err != nil {
		return errors.New("invalid JSON body: " + err.Error())
	}
	return nil
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func writeError(w http.ResponseWriter, status int, message string) {
	writeJSON(w, status, map[string]any{
		"error":        message,
		"timestamp_ms": time.Now().UnixMilli(),
	})
}
