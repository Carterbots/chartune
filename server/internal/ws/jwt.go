package ws

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"
)

// Claims is the subset of JWT claims the sync service relies on.
// Timestamps are UTC Unix seconds, per the JWT standard; wire
// messages in this package use UTC Unix milliseconds (_ms).
type Claims struct {
	Subject   string `json:"sub"`
	UserID    string `json:"user_id"`
	RoomID    string `json:"room_id"`
	// Role is the authorization role for REST endpoints:
	// "" / "user" for listeners, "creator" for scene creators,
	// "moderator" or "admin" for Echo moderation. Scene ownership
	// is always checked against the database, never trusted from
	// the token alone.
	Role string `json:"role"`
	IssuedAt  int64  `json:"iat"`
	NotBefore int64  `json:"nbf"`
	ExpiresAt int64  `json:"exp"`
}

// EffectiveUserID prefers the explicit user_id claim over sub.
func (c Claims) EffectiveUserID() string {
	if c.UserID != "" {
		return c.UserID
	}
	return c.Subject
}

var errInvalidToken = errors.New("ws: invalid token")

// VerifyHS256 validates an HS256 JWT with the standard library only:
// signature (constant-time compare), alg pinning, and exp/nbf window.
func VerifyHS256(token, secret string, now time.Time) (Claims, error) {
	if secret == "" {
		return Claims{}, errors.New("ws: JWT secret not configured")
	}
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return Claims{}, errInvalidToken
	}
	headerJSON, err := base64.RawURLEncoding.DecodeString(parts[0])
	if err != nil {
		return Claims{}, errInvalidToken
	}
	var header struct {
		Alg string `json:"alg"`
		Typ string `json:"typ"`
	}
	if err := json.Unmarshal(headerJSON, &header); err != nil {
		return Claims{}, errInvalidToken
	}
	if header.Alg != "HS256" {
		return Claims{}, fmt.Errorf("%w: unexpected alg %q", errInvalidToken, header.Alg)
	}
	signature, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil {
		return Claims{}, errInvalidToken
	}
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte(parts[0] + "." + parts[1]))
	if !hmac.Equal(signature, mac.Sum(nil)) {
		return Claims{}, errInvalidToken
	}
	claimsJSON, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		return Claims{}, errInvalidToken
	}
	var claims Claims
	if err := json.Unmarshal(claimsJSON, &claims); err != nil {
		return Claims{}, errInvalidToken
	}
	nowUnix := now.Unix()
	if claims.ExpiresAt <= 0 || nowUnix >= claims.ExpiresAt {
		return Claims{}, fmt.Errorf("%w: expired", errInvalidToken)
	}
	if claims.NotBefore > 0 && nowUnix < claims.NotBefore {
		return Claims{}, fmt.Errorf("%w: not yet valid", errInvalidToken)
	}
	if claims.EffectiveUserID() == "" {
		return Claims{}, fmt.Errorf("%w: missing user identity", errInvalidToken)
	}
	return claims, nil
}
