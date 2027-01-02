# ActiDuo Engineering Constitution (`AGENTS.md`)

All coding agents working in this repository MUST read and strictly follow these architectural, security, and SDLC rules.

---

## 1. Architecture & Tech Stack Invariants

- **Frontend (`frontend/`)**: React 19, Vite 8, native CSS (Apple Liquid Glass light/dark theme tokens), `oxlint`.
- **Backend (`backend/`)**: Java 25, **Spring Boot 4.1.1**, Spring Web MVC, Spring Data JPA, H2 (local/test) & Neon PostgreSQL (cloud).
  - **Jackson 3 Package Rule**: Spring Boot 4.x uses **Jackson 3** (`tools.jackson.databind.ObjectMapper` / `tools.jackson.databind.json.JsonMapper`), while annotations remain `com.fasterxml.jackson.annotation.*`.
  - **No Manual JSON String Concatenation**: Never build JSON payloads with `String.format` or parse JSON responses with regex in new or refactored code; always use Jackson `ObjectMapper`.
- **Edge & Cloud Scheduling (`cloudflare-worker-relay.js`)**: Cloudflare Workers (ESM), Upstash QStash (delayed jobs & Cron), Upstash Redis (version locks & snapshots), PushPlus / WeChat Official Account Sandbox / Bark push channels.
- **Timezone Pinning**: Always explicitly use `ZoneId.of("Asia/Shanghai")` (UTC+8) for all server/worker timestamps, cron schedules, and deadline/habit calculations. Never call timezone-implicit `LocalDateTime.now()`.
- **Shell Environment**: Windows PowerShell 5.1. Do **not** use bash `&&` / `||` chaining or POSIX-only commands (`rm -rf`, `grep`, `head -n`). Use `;`, check `$LASTEXITCODE`, and run `.\mvnw.cmd` from `backend/`.

---

## 2. Role & Directory Boundaries

To prevent merge conflicts across multi-conversation agent workflows, strictly stay within the directory scope assigned in your prompt:

1. **Backend & Edge Engineer Scope**:
   - Allowed: `backend/**`, `cloudflare-worker-relay.js`, `Dockerfile`, `backend/Dockerfile`, backend/env sections of `README.md`, and the assigned section of `PROGRESS.md`.
   - Forbidden: Never edit any file under `frontend/**`.
2. **Frontend & UX Engineer Scope**:
   - Allowed: `frontend/**`, frontend sections of `README.md`, and the assigned section of `PROGRESS.md`.
   - Forbidden: Never edit any file under `backend/**`, `cloudflare-worker-relay.js`, or `Dockerfile`.
3. **Secret Isolation Red Line**:
   - **NEVER** read, print, modify, or commit `backend/src/main/resources/application-local.properties`.
   - **NEVER** hardcode real API keys, tokens, or personal URLs in source code or tests.

---

## 3. Canonical Naming & Security Baselines

All services (Frontend, Backend, Cloudflare Worker) MUST use these exact environment variable and header names so cross-service contracts never diverge:

| Purpose | Env Variable | Spring Property | HTTP Header |
|---|---|---|---|
| Workspace Access Guard | `APP_ACCESS_TOKEN` | `app.security.access-token` | `Authorization: Bearer <token>` |
| Edge Worker Shared Secret | `RELAY_SECRET` | `reminder.qstash.relay-secret` | `X-Relay-Secret` (QStash: `Upstash-Forward-X-Relay-Secret`) |
| H2 Console Toggle | `H2_CONSOLE_ENABLED` | `spring.h2.console.enabled` | Default `false` in `application.properties` |

### Mandatory Security Controls
- **Constant-Time Secret Comparison**: Always compare tokens/secrets using constant-time byte comparison (`MessageDigest.isEqual` in Java; full-length UTF-8 byte XOR loop in Worker JS) to prevent timing attacks.
- **Local Dev Ergonomics**: When `APP_ACCESS_TOKEN` is unset/blank, allow local requests without authentication and log a single startup `WARN`. When set, protect all `/api/**` routes except `OPTIONS` preflight, `GET /api/health`, `GET /api/auth/status`, `POST /api/auth/verify`, and verified webhook callbacks (`/api/wechat/webhook/**`).
- **Zero SSRF**: Never `fetch()` arbitrary URLs passed in request JSON bodies. Outbound push destinations in both Backend and Cloudflare Worker must resolve strictly through hardcoded official provider allowlists (`https://www.pushplus.plus/send`, `https://sctapi.ftqq.com/...`, `https://api.day.app/...` or admin-configured `env.BARK_URL`). Sanitize all path segments (e.g., Redis keys) with strict alphanumeric checks.

---

## 4. Data Integrity, CRUD Completeness & AI Safety

1. **Soft Delete First (Recycle Bin)**:
   - Standard user/API deletion of `Project` and `Task` entities MUST be a **soft delete** (`deletedAt` timestamp), immediately canceling pending cloud reminders and syncing the Redis briefing snapshot.
   - All active queries (`GET /api/projects`, `GET /api/tasks`, AI context builders, daily briefings, queued reminder promoters) MUST exclude soft-deleted tasks and tasks belonging to soft-deleted projects.
   - Physical database removal is only permitted on explicit permanent-purge endpoints (`/permanent`) or scheduled 30-day trash expiration.
2. **Lossless Partial Updates**:
   - Sub-actions (such as withdrawing a reminder or moving status) must use dedicated sub-resource endpoints (e.g., `DELETE /api/tasks/{id}/reminder`) or true partial `PATCH /api/tasks/{id}` so unsubmitted fields like `description` are never wiped to `null`.
3. **Two-Phase Confirmation for AI Butler Mutations**:
   - LLM Agent tools MUST NOT directly overwrite or delete existing `Task` or `Project` records in the database.
   - Any AI-initiated modification (rescheduling, editing, moving to trash) MUST generate a **Pending Action proposal** (`PendingAction` with before/after diff and expiration) that only executes after explicit user confirmation (Web UI confirm button or explicit WeChat confirmation reply).
4. **Transaction Hygiene**:
   - Keep `@Transactional` blocks strictly scoped to database operations. Never hold open a DB transaction while making synchronous external HTTP calls (QStash, Upstash Redis, LLM, Weather, WeChat).

---

## 5. Mandatory SDLC Verification Gates

No task is considered complete until all applicable verification gates pass locally with **0 errors**:

- **Backend (`backend/`)**:
  - Write or update automated JUnit 5 + `MockMvc` integration tests covering happy paths, edge cases, auth `401`/`200`, and regression scenarios (using in-memory H2, zero external network dependency).
  - Run: `Set-Location backend; .\mvnw.cmd test` -> Must pass 100%.
- **Edge Worker (`cloudflare-worker-relay.js`)**:
  - Run: `node --input-type=module --check cloudflare-worker-relay.js` -> Must exit `0`.
- **Frontend (`frontend/`)**:
  - Run: `Set-Location frontend; npm run lint; if ($LASTEXITCODE -eq 0) { npm run build }` -> Must pass `oxlint` (0 warnings/errors) and `vite build`.

### Delivery & `PROGRESS.md` Sign-Off Protocol
1. **Before Starting**: Always read `PROGRESS.md` first to inspect current roadmap status, frozen upstream API contracts, and any `🔴 Changes Requested` audit items.
2. **Upon Completion**: Update your assigned sub-phase section in `PROGRESS.md` concisely (**<= 25 lines**, no raw terminal log dumps) with:
   - **Status**: Set strictly to `🟡 Pending Review` (NEVER mark `🟢 Approved` yourself; only the Principal Architect / QA Gatekeeper grants approval or marks `🔴 Changes Requested`).
   - **Files Created / Modified**: Exact file list confirming boundary compliance.
   - **Frozen API & Env Contracts / UI Summary**: Endpoints, request/response JSON shapes, and env vars.
   - **Verification Summary**: Single-line pass counts for exact test/lint/build commands executed.
