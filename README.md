# ActiDuo

A full-stack task management workspace with Serverless offline scheduling, LLM-assisted task parsing, multi-source weather daily briefings, and dual-channel push notifications.

---

## Architecture

```mermaid
flowchart LR
    Client["Web / iOS PWA<br/>React 19 + Vite 8"] -->|HTTPS / REST| API["Backend Service<br/>Spring Boot 4.1 / Java 25"]
    API -->|Spring Data JPA| DB["Neon PostgreSQL<br/>(Local: H2 File DB)"]
    API -->|Delayed Jobs & Cron| QStash["Upstash QStash"]
    API -->|Snapshots & Version Tokens| Redis["Upstash Redis"]
    API -->|OpenAI-Compatible API| LLM["SiliconFlow LLM<br/>DeepSeek-V4.1-Flash"]
    API -->|3-Tier Weather| Weather["HKO / QWeather / Open-Meteo"]
    QStash -->|Trigger / Multi-hop Relay| Worker["Cloudflare Worker<br/>Edge Relay & Briefing"]
    Worker -->|Verify Version / Read Snapshot| Redis
    Worker -->|Generate Briefing| LLM
    Worker -->|Fetch Weather| Weather
    Worker -->|Dual-Channel Fan-out| PushPlus["PushPlus (WeChat)"]
    Worker -->|Dual-Channel Fan-out| Bark["Bark (iOS APNs)"]
```

---

## Key Engineering Highlights

- **Serverless Multi-Hop Delayed Relay (>7 Days)**
  - Upstash QStash free tier caps single-hop delay at 7 days. Reminders exceeding 6d 18h are routed through a Cloudflare Worker relay that re-enqueues 6-day hops until the target epoch.
  - Each scheduled reminder writes a UUID version token to Upstash Redis (`actiduo:remind:{taskId}`). On task update, completion, or deletion, the token is rotated or cleared so stale multi-hop deliveries are safely discarded at the edge.
- **Dual-Channel Push Fan-out & Anti-Duplicate Safeguards**
  - Supports parallel delivery to **PushPlus (WeChat)** and **Bark (iOS APNs)** with custom notification grouping and app icon support.
  - Same-minute reminders are automatically staggered to avoid upstream rate limits; updating the daily briefing Cron purges orphan `/briefing` schedules in QStash and sets `Upstash-Retries: 0` to prevent duplicate notifications.
- **3-Tier Weather Fallback Pipeline**
  - Resolves weather by priority with silent degradation: **Hong Kong Observatory (HKO) Open Data API** for Hong Kong → **QWeather API** (CMA data, with GZIP decompression and custom API Host support) when configured → **Open-Meteo** (including precipitation volume) as a keyless global fallback.
- **Production Consistency & Secret Isolation**
  - Explicit `Asia/Shanghai` timezone pinning across Docker images, JVM scheduling calculations, and edge Worker timestamps to prevent UTC offset drift.
  - Read-only transactional boundaries (`@Transactional(readOnly = true)`) on Redis snapshot synchronization to avoid Hibernate `LazyInitializationException` on lazy `Project` relations.
  - Zero hardcoded secrets in version control; local overrides live in gitignored `application-local.properties`, and cloud deployments inject configuration strictly via environment variables.
- **Frontend UX & Visual Architecture**
  - Five-view SPA (`/`, `/board`, `/timeline`, `/reminders`, `/settings`) with deadline-sorted Kanban columns, 6-bucket Timeline aggregation (`Overdue`, `Today`, `Next 7 Days`, `8–30 Days`, `>30 Days`, `Unscheduled`), and JSON data export.
  - Apple Liquid Glass CSS token system (light & dark themes) with explicit stacking-context `z-index` layering, mobile responsive breakpoints, and iOS PWA manifest/icons.

---

## Tech Stack

| Layer | Technologies |
|---|---|
| Frontend | React 19, Vite 8, Native CSS (Liquid Glass, Responsive, PWA), `oxlint` |
| Backend | Spring Boot 4.1, Java 25, Spring Web MVC, Spring Data JPA |
| Persistence | Neon Serverless PostgreSQL (Production), H2 File DB (Local), Upstash Redis |
| Scheduling & Edge | Upstash QStash (Delayed Publish & Cron), Cloudflare Workers |
| AI & Weather | SiliconFlow OpenAI-Compatible API (`deepseek-ai/DeepSeek-V4.1-Flash`), HKO API, QWeather, Open-Meteo |
| Notifications | PushPlus (WeChat), Bark (iOS Native Push) |
| CI/CD & Hosting | GitHub `main` → Render (Docker Backend) + Cloudflare Pages (Frontend) |

---

## RESTful API Reference

Full CRUD for `Project` and `Task` resources plus AI parsing, daily briefing management, and health checks:

| Domain | Method | Endpoint | Description |
|---|---|---|---|
| Health | `GET` | `/api/health` | Service liveness check |
| Projects | `GET` | `/api/projects` | List all projects |
| Projects | `GET` | `/api/projects/{id}` | Fetch project by ID |
| Projects | `POST` | `/api/projects` | Create a new project |
| Projects | `PUT` | `/api/projects/{id}` | Update project name or icon |
| Projects | `DELETE` | `/api/projects/{id}` | Delete project and cancel child cloud reminders |
| Tasks | `GET` | `/api/tasks?projectId=` | List tasks (optional project filter) |
| Tasks | `GET` | `/api/tasks/{id}` | Fetch task by ID |
| Tasks | `POST` | `/api/tasks` | Create task, schedule cloud reminder, sync Redis snapshot |
| Tasks | `PUT` | `/api/tasks/{id}` | Update task, reschedule/cancel reminder, sync snapshot |
| Tasks | `DELETE` | `/api/tasks/{id}` | Delete task and cancel pending cloud reminder |
| Reminders | `GET` | `/api/tasks/reminder-config` | Query WeChat & Bark channel readiness |
| Reminders | `POST` | `/api/tasks/sync-reminders` | Promote queued >7d local reminders into QStash window |
| AI | `POST` | `/api/ai/parse-task` | Parse free-form input into structured task items |
| Briefing | `GET` | `/api/ai/briefing/config` | Read daily briefing schedule, enabled state, and city |
| Briefing | `PUT` | `/api/ai/briefing/config` | Update briefing config and recreate single QStash Cron |
| Briefing | `POST` | `/api/ai/briefing/run` | Generate briefing preview or dispatch immediate test push |

---

## SDLC Practice

This repository follows a complete 6-stage Software Development Life Cycle:
1. **Requirements**: Defined multi-device Kanban CRUD, offline cloud delivery, AI task parsing/briefing, and zero-cost cloud hosting constraints.
2. **Design**: Separated SPA frontend, Spring Boot REST API, relational schema (`Project 1:N Task`), and Serverless edge relay for offline reliability.
3. **Implementation**: Layered backend (`controller` / `service` / `repository` / `entity`) with environment-driven configuration and strict secret isolation.
4. **Verification**: Verified every change via Maven compilation (`mvnw test-compile`), `oxlint` static analysis, `vite build`, and end-to-end cloud integration checks.
5. **Deployment**: Automated CI/CD on `main` pushes to Render (Docker) and Cloudflare Pages, alongside edge Worker deployment.
6. **Maintenance**: Resolved real production issues including container UTC timezone drift, Hibernate lazy-load transaction boundaries, QStash retry deduplication, LLM latency optimization, and CSS stacking contexts.

---

## Environment Variables

Configure via **Render Environment** (backend), **Cloudflare Worker Variables & Secrets** (edge worker), or gitignored `backend/src/main/resources/application-local.properties` (local dev):

| Variable | Scope | Required | Example / Placeholder |
|---|---|---|---|
| `SPRING_DATASOURCE_URL` | Backend (Cloud) | Cloud only | `jdbc:postgresql://<HOST>/<DB>?sslmode=require` |
| `SPRING_DATASOURCE_DRIVER` | Backend (Cloud) | Cloud only | `org.postgresql.Driver` |
| `SPRING_DATASOURCE_USERNAME` | Backend (Cloud) | Cloud only | `<DB_USER>` |
| `SPRING_DATASOURCE_PASSWORD` | Backend (Cloud) | Cloud only | `<DB_PASSWORD>` |
| `CORS_ALLOWED_ORIGINS` | Backend | Cloud only | `https://<YOUR_FRONTEND_DOMAIN>` |
| `QSTASH_TOKEN` | Backend & Worker | For reminders | `<YOUR_QSTASH_TOKEN>` |
| `QSTASH_BASE_URL` / `QSTASH_URL` | Backend & Worker | Optional | `https://qstash-eu-central-1.upstash.io` |
| `QSTASH_RELAY_URL` | Backend | For >7d & Bark | `https://<YOUR_WORKER_SUBDOMAIN>.workers.dev` |
| `UPSTASH_REDIS_REST_URL` | Backend & Worker | For snapshots/cancel | `https://<YOUR_REDIS_INSTANCE>.upstash.io` |
| `UPSTASH_REDIS_REST_TOKEN` | Backend & Worker | For snapshots/cancel | `<YOUR_REDIS_REST_TOKEN>` |
| `WECHAT_PUSH_TOKEN` | Backend | Optional | `<YOUR_PUSHPLUS_TOKEN>` |
| `WECHAT_CHANNEL` | Backend | Optional | `wechat` (recommended) or `clawbot` |
| `BARK_URL` | Backend & Worker | Optional | `https://api.day.app/<YOUR_BARK_KEY>` |
| `BARK_ICON` | Backend & Worker | Optional | `https://<YOUR_FRONTEND_DOMAIN>/actiduo-icon.png` |
| `AI_API_KEY` | Backend & Worker | For AI features | `<YOUR_SILICONFLOW_API_KEY>` |
| `AI_BASE_URL` | Backend & Worker | Optional | `https://api.siliconflow.cn/v1/chat/completions` |
| `AI_MODEL` | Backend & Worker | Optional | `deepseek-ai/DeepSeek-V4.1-Flash` |
| `QWEATHER_API_KEY` | Backend & Worker | Optional | `<YOUR_QWEATHER_API_KEY>` |
| `QWEATHER_API_HOST` | Backend & Worker | Optional | `<YOUR_QWEATHER_HOST>.re.qweatherapi.com` |
| `VITE_API_URL` | Frontend (Cloud) | Cloud only | `https://<YOUR_BACKEND_DOMAIN>/api` |

---

## Local Development

### Prerequisites
- Node.js 20+ & npm
- JDK 25

### 1. Run Backend (Defaults to Local H2)
```bash
cd backend
./mvnw spring-boot:run
```
API runs at `http://localhost:8080`. H2 console is available at `http://localhost:8080/h2-console` (`jdbc:h2:file:./data/kanban`, user `sa`, empty password).

### 2. Run Frontend
```bash
cd frontend
npm install
npm run dev
```
Open `http://localhost:5173`.

---

## Project Structure

```text
kanban-fullstack/
├── Dockerfile                        # Root multi-stage Docker build for cloud deployment
├── cloudflare-worker-relay.js        # Edge Worker: >7d relay, version check, daily briefing fan-out
├── backend/                          # Spring Boot REST API
│   ├── Dockerfile
│   └── src/main/java/com/example/backend/
│       ├── config/                   # CORS configuration
│       ├── controller/               # Project, Task, AI, Health controllers
│       ├── entity/                   # JPA entities (Project, Task)
│       ├── repository/               # Spring Data JPA repositories
│       ├── service/                  # Reminder scheduler, AI assistant, daily briefing & weather
│       └── DataSeeder.java           # Initial sample workspace seeder
└── frontend/                         # React 19 + Vite 8 SPA
    ├── index.html                    # PWA meta tags and app icons
    ├── public/                       # App icons & manifest.json
    └── src/
        ├── App.jsx                   # Five-view workspace & API client
        └── App.css                   # Apple Liquid Glass light/dark theme & responsive rules
```
