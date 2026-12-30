# chartune Server

Go 服务端模块包含两个独立进程：REST API（`cmd/api`）和 WebSocket 同步服务（`cmd/sync`）。数据与基础设施实现位于 `internal/`，SQL 迁移位于 `migrations/`。

## 目录结构

| 路径 | 职责 |
| --- | --- |
| `cmd/api/` | HTTP 路由、身份认证、天气/目录/存储、Echo、UGC、行走事件及创作者分析。 |
| `cmd/sync/` | 独立 WebSocket 服务入口。 |
| `internal/geo/` | PostGIS 地理查询、Echo 持久化、行走事件与聚合分析。 |
| `internal/storage/` | S3 兼容对象存储预签名及 CDN URL。 |
| `internal/weather/` | 第三方天气代理和 Redis 缓存。 |
| `internal/ws/` | WebSocket 身份校验、房间状态广播和连接管理。 |
| `migrations/` | 按编号顺序应用的 PostgreSQL/PostGIS SQL 迁移。 |

业务路由及请求/响应契约以 `cmd/api/main.go` 的注册和对应 handler 为准；同步消息契约见 [`SPEC.md`](../SPEC.md) §5.2。创作者分析 API 不代表仓库包含 Web 创作者后台。

## 运行依赖与配置

服务需要 Go 1.22+。API 和 Sync 是分开的进程，分别默认监听 `:8080`、`:8081`；它们各自提供 `/healthz`。应用还依赖 PostgreSQL/PostGIS、Redis，以及相应功能所需的天气供应商和 S3 兼容对象存储。

| 环境变量 | 默认/要求 | 用途 |
| --- | --- | --- |
| `API_ADDR` | `:8080` | API 监听地址。 |
| `SYNC_ADDR` | `:8081` | Sync 监听地址。 |
| `DATABASE_URL` | API 初始化必需 | PostgreSQL 连接。 |
| `REDIS_ADDR` | `localhost:6379` | Redis 地址。 |
| `REDIS_PASSWORD` | 可选 | Redis 密码。 |
| `REDIS_DB` | `0` | Redis 数据库编号。 |
| `JWT_SECRET` | Sync 启动必需；API 鉴权接口也需要 | JWT 验证密钥，必须通过部署密钥管理提供。 |
| `WS_ALLOWED_ORIGINS` | 按部署配置 | Sync WebSocket 允许来源。 |
| `QWEATHER_API_KEY`、`QWEATHER_HOST` | 视 CN 天气请求需要 | 和风天气代理。 |
| `OPENWEATHER_API_KEY` | 视 Global 天气请求需要 | OpenWeather 代理。 |
| `S3_BUCKET` | 存储服务初始化必需 | 对象存储 Bucket。 |
| `S3_ENDPOINT`、`S3_REGION` | Region 默认 `us-east-1` | S3 兼容端点及区域。 |
| `S3_ACCESS_KEY_ID`、`S3_SECRET_ACCESS_KEY` | 可配置或使用 SDK 凭据链 | 对象存储凭据。 |
| `S3_USE_PATH_STYLE` | 布尔配置 | 是否使用 path-style S3 URL。 |
| `CDN_BASE_URL` | 资源 URL 功能需要 | CDN 根地址。 |

具体环境变量读取、默认值及功能降级行为以 `cmd/api/main.go`、`cmd/sync/main.go`、`internal/storage/storage.go` 和 `internal/weather/weather.go` 为准。不要将真实凭据提交到仓库或放入客户端；API/Sync 的监听地址也不构成生产反向代理与 TLS 配置。

## 本地验证

在 `server/` 目录运行 Go 单元测试：

```sh
go test ./...
```

运行服务入口分别使用 `go run ./cmd/api` 和 `go run ./cmd/sync`。启动 API 需要可用的 PostgreSQL/PostGIS、Redis 和 S3 Bucket 配置；Sync 需要 Redis 和 `JWT_SECRET`。

## 数据库迁移与健康检查

1. `0001_init.sql` 初始化扩展及作品、声音锚点等基础结构。
2. `0002_echo_analytics.sql` 增加 Echo 治理、行走会话/事件及分析所需结构。

迁移由部署流程按编号顺序应用；服务构建/发布不会自动完成数据库迁移。API 健康检查覆盖数据库和 Redis，Sync 健康检查覆盖 Redis；健康检查成功不代表天气、存储、身份或所有业务接口均已正确配置。

## 数据流边界

- 音频文件不经 Go API 中转：客户端获取预签名 URL 后直接与对象存储交互，下载可经 CDN。
- WebSocket 用于同伴状态，而非实时音频传输；连接存活和客户端位置新鲜度是不同概念。
- Echo、UGC 上传和审核等操作按路由要求鉴权；不要在文档或日志中记录 Bearer token。
- `walk_sessions` / `walk_events` 有服务端模型和 API，但这不表示当前移动端已接入全部会话统计流程。

发布产物、工作流配置和本地开发入口见[构建与发布说明](../docs/build-and-release.md)。服务端源码在本仓库没有独立部署脚本、容器编排或自动迁移工具；部署者需要提供并管理外部服务。
