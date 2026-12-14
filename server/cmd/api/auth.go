package main

import (
	"context"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/Carterbots/chartune/server/internal/geo"
	"github.com/Carterbots/chartune/server/internal/ws"
)

// Authentication for the Echo / walk-session / creator-analytics
// endpoints. Tokens are HS256 JWTs verified with the same code as the
// sync service (internal/ws.VerifyHS256); JWT_SECRET configures the
// shared secret. When it is unset the protected endpoints answer 503
// instead of silently accepting unauthenticated traffic, while the
// pre-existing public endpoints keep working unchanged.

type claimsContextKey struct{}

// requireAuth is chi middleware enforcing a Bearer JWT.
func (s *apiServer) requireAuth(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if s.jwtSecret == "" {
			writeError(w, http.StatusServiceUnavailable,
				"authentication is not configured (JWT_SECRET)")
			return
		}
		header := r.Header.Get("Authorization")
		scheme, token, found := strings.Cut(header, " ")
		if !found || !strings.EqualFold(scheme, "Bearer") || strings.TrimSpace(token) == "" {
			writeError(w, http.StatusUnauthorized, "Bearer token is required")
			return
		}
		claims, err := ws.VerifyHS256(strings.TrimSpace(token), s.jwtSecret, time.Now())
		if err != nil {
			writeError(w, http.StatusUnauthorized, "invalid or expired token")
			return
		}
		ctx := context.WithValue(r.Context(), claimsContextKey{}, claims)
		next.ServeHTTP(w, r.WithContext(ctx))
	})
}

// claimsFrom returns the authenticated claims stored by requireAuth.
func claimsFrom(r *http.Request) (ws.Claims, bool) {
	claims, ok := r.Context().Value(claimsContextKey{}).(ws.Claims)
	return claims, ok && claims.EffectiveUserID() != ""
}

// isModerator reports whether the token carries a moderation role.
// Scene ownership is still checked in the geo layer against the DB.
func isModerator(claims ws.Claims) bool {
	return claims.Role == "moderator" || claims.Role == "admin"
}

// writeStoreError maps geo sentinel errors to HTTP statuses. Internal
// errors are logged with detail and answered generically so SQL
// internals never reach clients.
func (s *apiServer) writeStoreError(w http.ResponseWriter, err error, fallback string) {
	switch {
	case errors.Is(err, geo.ErrInvalidInput), errors.Is(err, geo.ErrInvalidCoordinates):
		writeError(w, http.StatusBadRequest, clientMessage(err))
	case errors.Is(err, geo.ErrNotFound):
		writeError(w, http.StatusNotFound, "not found")
	case errors.Is(err, geo.ErrForbidden):
		writeError(w, http.StatusForbidden, "forbidden")
	case errors.Is(err, geo.ErrConflict):
		writeError(w, http.StatusConflict, clientMessage(err))
	default:
		s.logger.Error(fallback, "error", err)
		writeError(w, http.StatusInternalServerError, fallback)
	}
}

// clientMessage strips internal package prefixes from sentinel error
// messages that are safe to show to clients.
func clientMessage(err error) string {
	msg := err.Error()
	for _, prefix := range []string{
		"geo: invalid input: ", "geo: conflict: ", "geo: ",
	} {
		msg = strings.TrimPrefix(msg, prefix)
	}
	return msg
}
