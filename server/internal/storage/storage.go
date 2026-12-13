// Package storage issues S3 presigned URLs and builds CDN URLs.
// Audio files never transit the Go server or the database: clients
// upload directly to object storage with a presigned PUT and download
// from the CDN domain.
package storage

import (
	"context"
	"errors"
	"fmt"
	"net/url"
	"path"
	"strings"
	"time"

	"github.com/aws/aws-sdk-go-v2/aws"
	awsconfig "github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/credentials"
	"github.com/aws/aws-sdk-go-v2/service/s3"
)

// Config describes the S3-compatible bucket and CDN front door.
// Credentials come from server environment variables (cmd/api).
type Config struct {
	Endpoint        string // empty for AWS S3; set for MinIO/R2/OSS etc.
	Region          string
	Bucket          string
	AccessKeyID     string
	SecretAccessKey string
	UsePathStyle    bool
	CDNBaseURL      string // e.g. https://cdn.chartune.example
}

// Service presigns uploads/downloads for one bucket.
type Service struct {
	client  *s3.Client
	presign *s3.PresignClient
	bucket  string
	cdnBase string
}

// New builds the S3 client. Static credentials are used when provided;
// otherwise the AWS default credential chain applies.
func New(ctx context.Context, cfg Config) (*Service, error) {
	if cfg.Bucket == "" {
		return nil, errors.New("storage: S3_BUCKET is required")
	}
	if cfg.Region == "" {
		cfg.Region = "us-east-1"
	}
	loadOptions := []func(*awsconfig.LoadOptions) error{
		awsconfig.WithRegion(cfg.Region),
	}
	if cfg.AccessKeyID != "" && cfg.SecretAccessKey != "" {
		loadOptions = append(loadOptions, awsconfig.WithCredentialsProvider(
			credentials.NewStaticCredentialsProvider(cfg.AccessKeyID, cfg.SecretAccessKey, "")))
	}
	awsCfg, err := awsconfig.LoadDefaultConfig(ctx, loadOptions...)
	if err != nil {
		return nil, fmt.Errorf("storage: load aws config: %w", err)
	}
	client := s3.NewFromConfig(awsCfg, func(o *s3.Options) {
		if cfg.Endpoint != "" {
			o.BaseEndpoint = aws.String(cfg.Endpoint)
		}
		o.UsePathStyle = cfg.UsePathStyle
	})
	return &Service{
		client:  client,
		presign: s3.NewPresignClient(client),
		bucket:  cfg.Bucket,
		cdnBase: strings.TrimRight(cfg.CDNBaseURL, "/"),
	}, nil
}

// allowedExtensions mirrors the .ctune package contents: audio stems,
// the package itself, covers and JSON documents.
var allowedExtensions = map[string]bool{
	".ogg":   true,
	".wav":   true,
	".ctune": true,
	".webp":  true,
	".json":  true,
}

// ValidateObjectKey rejects absolute keys, traversal and unsupported
// file types before any URL is signed.
func ValidateObjectKey(key string) error {
	if key == "" || len(key) > 512 {
		return errors.New("storage: object_key is required and must be <= 512 chars")
	}
	if strings.HasPrefix(key, "/") || strings.Contains(key, "\\") {
		return errors.New("storage: object_key must be a relative slash path")
	}
	for _, segment := range strings.Split(key, "/") {
		if segment == "" || segment == "." || segment == ".." {
			return errors.New("storage: object_key contains an invalid path segment")
		}
	}
	if !allowedExtensions[strings.ToLower(path.Ext(key))] {
		return errors.New("storage: object_key extension must be .ogg, .wav, .ctune, .webp or .json")
	}
	return nil
}

// PresignPut returns a short-lived URL the client PUTs the file to
// directly, plus its expiry as UTC Unix milliseconds.
func (s *Service) PresignPut(ctx context.Context, objectKey, contentType string, expires time.Duration) (string, int64, error) {
	if err := ValidateObjectKey(objectKey); err != nil {
		return "", 0, err
	}
	if contentType == "" {
		return "", 0, errors.New("storage: content_type is required")
	}
	if expires <= 0 {
		expires = 15 * time.Minute
	}
	if expires > time.Hour {
		expires = time.Hour
	}
	request, err := s.presign.PresignPutObject(ctx, &s3.PutObjectInput{
		Bucket:      aws.String(s.bucket),
		Key:         aws.String(objectKey),
		ContentType: aws.String(contentType),
	}, s3.WithPresignExpires(expires))
	if err != nil {
		return "", 0, fmt.Errorf("storage: presign put: %w", err)
	}
	return request.URL, time.Now().Add(expires).UnixMilli(), nil
}

// PresignGet returns a short-lived signed download URL for private
// objects that are not served through the CDN.
func (s *Service) PresignGet(ctx context.Context, objectKey string, expires time.Duration) (string, int64, error) {
	if err := ValidateObjectKey(objectKey); err != nil {
		return "", 0, err
	}
	if expires <= 0 {
		expires = 15 * time.Minute
	}
	if expires > 24*time.Hour {
		expires = 24 * time.Hour
	}
	request, err := s.presign.PresignGetObject(ctx, &s3.GetObjectInput{
		Bucket: aws.String(s.bucket),
		Key:    aws.String(objectKey),
	}, s3.WithPresignExpires(expires))
	if err != nil {
		return "", 0, fmt.Errorf("storage: presign get: %w", err)
	}
	return request.URL, time.Now().Add(expires).UnixMilli(), nil
}

// DownloadURL joins the CDN base URL with an object key, escaping
// each path segment. Reads go to the CDN, never through this server.
func (s *Service) DownloadURL(objectKey string) (string, error) {
	if err := ValidateObjectKey(objectKey); err != nil {
		return "", err
	}
	if s.cdnBase == "" {
		return "", errors.New("storage: CDN_BASE_URL is not configured")
	}
	segments := strings.Split(objectKey, "/")
	for i, segment := range segments {
		segments[i] = url.PathEscape(segment)
	}
	return s.cdnBase + "/" + strings.Join(segments, "/"), nil
}
