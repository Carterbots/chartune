// Package weather proxies QWeather (region=CN) and OpenWeather
// (region=GLOBAL) behind a 15-minute Redis grid cache, mapping
// provider codes onto the unified weather_code enum shared with
// libctune (core/libctune/include/ctune_api.h). Provider API keys
// exist only in server environment variables; clients always ask this
// backend. Coordinates are WGS-84.
package weather

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/redis/go-redis/v9"
)

// Unified weather codes; values must match ctune_weather_code_t.
const (
	CodeUnknown      = 0
	CodeClear        = 1
	CodeCloudy       = 2
	CodeOvercast     = 3
	CodeRain         = 4
	CodeSnow         = 5
	CodeFog          = 6
	CodeThunderstorm = 7
)

// Regions accepted by GET /api/v1/weather.
const (
	RegionCN     = "CN"
	RegionGlobal = "GLOBAL"
)

// CacheTTL is the Redis grid-cache lifetime mandated by SPEC 5.1.
const CacheTTL = 15 * time.Minute

var (
	// ErrInvalidRegion is returned for regions other than CN/GLOBAL.
	ErrInvalidRegion = errors.New("weather: region must be CN or GLOBAL")
	// ErrMissingAPIKey is returned when the provider key env var is unset.
	ErrMissingAPIKey = errors.New("weather: provider API key not configured")
	// ErrUpstream wraps provider HTTP or payload failures.
	ErrUpstream = errors.New("weather: upstream provider error")
)

// Report is the normalized weather snapshot returned to clients.
type Report struct {
	WeatherCode     int     `json:"weather_code"`
	TemperatureC    float64 `json:"temperature_c"`
	WindSpeedMps    float64 `json:"wind_speed_mps"`
	HumidityPercent float64 `json:"humidity_percent"`
	Region          string  `json:"region"`
	Lat             float64 `json:"lat"`
	Lng             float64 `json:"lng"`
	ObservedAtMs    int64   `json:"observed_at_ms"`
}

// Config carries server-side credentials and endpoints. Keys are read
// from environment variables by cmd/api and passed in here.
type Config struct {
	RedisAddr         string
	RedisPassword     string
	RedisDB           int
	QWeatherAPIKey    string
	QWeatherHost      string // default devapi.qweather.com
	OpenWeatherAPIKey string
	HTTPClient        *http.Client
}

// Service is the caching weather proxy.
type Service struct {
	cfg   Config
	redis *redis.Client
	http  *http.Client
}

// New builds the service. Redis is required for the grid cache.
func New(cfg Config) *Service {
	if cfg.QWeatherHost == "" {
		cfg.QWeatherHost = "devapi.qweather.com"
	}
	client := cfg.HTTPClient
	if client == nil {
		client = &http.Client{Timeout: 8 * time.Second}
	}
	return &Service{
		cfg: cfg,
		redis: redis.NewClient(&redis.Options{
			Addr:     cfg.RedisAddr,
			Password: cfg.RedisPassword,
			DB:       cfg.RedisDB,
		}),
		http: client,
	}
}

// Close releases the Redis client.
func (s *Service) Close() error { return s.redis.Close() }

// Ping verifies Redis reachability (health checks).
func (s *Service) Ping(ctx context.Context) error {
	return s.redis.Ping(ctx).Err()
}

// gridKey partitions the SPEC §5.1 two-decimal grid by normalized
// provider region: weather:{region}:{grid_lat}:{grid_lng}.
func gridKey(lat, lng float64, region string) (string, float64, float64) {
	gridLat := math.Trunc(lat*100) / 100
	gridLng := math.Trunc(lng*100) / 100
	// Avoid "-0.00" keys for points just south/west of the origin.
	if gridLat == 0 {
		gridLat = 0
	}
	if gridLng == 0 {
		gridLng = 0
	}
	return fmt.Sprintf("weather:%s:%.2f:%.2f", region, gridLat, gridLng), gridLat, gridLng
}

// Get returns current weather for a WGS-84 point, serving the Redis
// grid cache when fresh and otherwise proxying the regional provider.
func (s *Service) Get(ctx context.Context, lat, lng float64, region string) (Report, error) {
	region = strings.ToUpper(strings.TrimSpace(region))
	if region != RegionCN && region != RegionGlobal {
		return Report{}, ErrInvalidRegion
	}
	if lat < -90 || lat > 90 || lng < -180 || lng > 180 ||
		math.IsNaN(lat) || math.IsNaN(lng) {
		return Report{}, errors.New("weather: latitude/longitude out of range")
	}
	key, gridLat, gridLng := gridKey(lat, lng, region)
	if cached, err := s.redis.Get(ctx, key).Bytes(); err == nil {
		var report Report
		if json.Unmarshal(cached, &report) == nil && report.Region == region {
			return report, nil
		}
	} else if !errors.Is(err, redis.Nil) {
		// Cache outage must not take weather down with it; fall
		// through to the provider and skip caching on write failure.
		_ = err
	}

	var report Report
	var err error
	if region == RegionCN {
		report, err = s.fetchQWeather(ctx, gridLat, gridLng)
	} else {
		report, err = s.fetchOpenWeather(ctx, gridLat, gridLng)
	}
	if err != nil {
		return Report{}, err
	}
	report.Region = region
	report.Lat = gridLat
	report.Lng = gridLng
	if payload, marshalErr := json.Marshal(report); marshalErr == nil {
		_ = s.redis.Set(ctx, key, payload, CacheTTL).Err()
	}
	return report, nil
}

func (s *Service) getJSON(ctx context.Context, rawURL string, out any) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, rawURL, nil)
	if err != nil {
		return fmt.Errorf("%w: build request: %v", ErrUpstream, err)
	}
	resp, err := s.http.Do(req)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrUpstream, err)
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return fmt.Errorf("%w: read body: %v", ErrUpstream, err)
	}
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("%w: status %d", ErrUpstream, resp.StatusCode)
	}
	if err := json.Unmarshal(body, out); err != nil {
		return fmt.Errorf("%w: decode: %v", ErrUpstream, err)
	}
	return nil
}

type qweatherResponse struct {
	Code string `json:"code"`
	Now  struct {
		ObsTime   string `json:"obsTime"`
		Temp      string `json:"temp"`
		Icon      string `json:"icon"`
		Humidity  string `json:"humidity"`
		WindSpeed string `json:"windSpeed"` // km/h
	} `json:"now"`
}

func (s *Service) fetchQWeather(ctx context.Context, lat, lng float64) (Report, error) {
	if s.cfg.QWeatherAPIKey == "" {
		return Report{}, ErrMissingAPIKey
	}
	// QWeather takes location as "lng,lat".
	query := url.Values{}
	query.Set("location", fmt.Sprintf("%.2f,%.2f", lng, lat))
	query.Set("key", s.cfg.QWeatherAPIKey)
	rawURL := "https://" + s.cfg.QWeatherHost + "/v7/weather/now?" + query.Encode()
	var payload qweatherResponse
	if err := s.getJSON(ctx, rawURL, &payload); err != nil {
		return Report{}, err
	}
	if payload.Code != "200" {
		return Report{}, fmt.Errorf("%w: qweather code %s", ErrUpstream, payload.Code)
	}
	icon, _ := strconv.Atoi(payload.Now.Icon)
	observedMs := time.Now().UnixMilli()
	if t, err := time.Parse(time.RFC3339, payload.Now.ObsTime); err == nil {
		observedMs = t.UnixMilli()
	}
	return Report{
		WeatherCode:     mapQWeatherIcon(icon),
		TemperatureC:    parseFloat(payload.Now.Temp),
		WindSpeedMps:    parseFloat(payload.Now.WindSpeed) / 3.6,
		HumidityPercent: parseFloat(payload.Now.Humidity),
		ObservedAtMs:    observedMs,
	}, nil
}

// mapQWeatherIcon maps QWeather icon codes onto the unified enum.
func mapQWeatherIcon(icon int) int {
	switch {
	case icon == 100 || icon == 150:
		return CodeClear
	case icon == 101 || icon == 102 || icon == 151 || icon == 152:
		return CodeCloudy
	case icon == 103 || icon == 104 || icon == 153 || icon == 154:
		return CodeOvercast
	case icon >= 302 && icon <= 304:
		return CodeThunderstorm
	case icon >= 300 && icon <= 399:
		return CodeRain
	case icon >= 400 && icon <= 499:
		return CodeSnow
	case icon >= 500 && icon <= 515:
		return CodeFog
	default:
		return CodeUnknown
	}
}

type openWeatherResponse struct {
	Weather []struct {
		ID int `json:"id"`
	} `json:"weather"`
	Main struct {
		Temp     float64 `json:"temp"`
		Humidity float64 `json:"humidity"`
	} `json:"main"`
	Wind struct {
		Speed float64 `json:"speed"` // m/s with units=metric
	} `json:"wind"`
	Dt int64 `json:"dt"` // Unix seconds
}

func (s *Service) fetchOpenWeather(ctx context.Context, lat, lng float64) (Report, error) {
	if s.cfg.OpenWeatherAPIKey == "" {
		return Report{}, ErrMissingAPIKey
	}
	query := url.Values{}
	query.Set("lat", strconv.FormatFloat(lat, 'f', 2, 64))
	query.Set("lon", strconv.FormatFloat(lng, 'f', 2, 64))
	query.Set("appid", s.cfg.OpenWeatherAPIKey)
	query.Set("units", "metric")
	rawURL := "https://api.openweathermap.org/data/2.5/weather?" + query.Encode()
	var payload openWeatherResponse
	if err := s.getJSON(ctx, rawURL, &payload); err != nil {
		return Report{}, err
	}
	if len(payload.Weather) == 0 {
		return Report{}, fmt.Errorf("%w: empty weather array", ErrUpstream)
	}
	observedMs := time.Now().UnixMilli()
	if payload.Dt > 0 {
		observedMs = payload.Dt * 1000
	}
	return Report{
		WeatherCode:     mapOpenWeatherID(payload.Weather[0].ID),
		TemperatureC:    payload.Main.Temp,
		WindSpeedMps:    payload.Wind.Speed,
		HumidityPercent: payload.Main.Humidity,
		ObservedAtMs:    observedMs,
	}, nil
}

// mapOpenWeatherID maps OpenWeather condition ids onto the unified enum.
func mapOpenWeatherID(id int) int {
	switch {
	case id >= 200 && id <= 299:
		return CodeThunderstorm
	case id >= 300 && id <= 599:
		return CodeRain
	case id >= 600 && id <= 699:
		return CodeSnow
	case id >= 700 && id <= 799:
		return CodeFog
	case id == 800:
		return CodeClear
	case id == 801 || id == 802:
		return CodeCloudy
	case id == 803 || id == 804:
		return CodeOvercast
	default:
		return CodeUnknown
	}
}

func parseFloat(text string) float64 {
	value, err := strconv.ParseFloat(strings.TrimSpace(text), 64)
	if err != nil {
		return 0
	}
	return value
}
