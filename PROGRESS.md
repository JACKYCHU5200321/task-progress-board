# ActiDuo SDLC Progress & Audit Ledger (`PROGRESS.md`)

> **Governance Rules**:
> 1. Keep each sub-phase entry concise (**<= 25 lines**). Never paste raw terminal logs or full diffs (`git diff` owns line-level history).
> 2. **Two-Step Sign-Off**: Implementation agents may ONLY set status to `🟡 Pending Review`. Only the Principal Architect / QA Gatekeeper may set `🟢 Approved` or `🔴 Changes Requested`.

**Status Legend**: `⚪ Not Started` | `🟡 Pending Review` | `🔴 Changes Requested` | `🟢 Approved`

---

## Roadmap Overview

| Sub-Phase | Scope | Owner Role | Status |
|---|---|---|---|
| **Phase 0-A** | Auth Guard, Edge SSRF Fix, Soft Delete Trash, Lossless PATCH/Reminder, Backup Import, Habit Fields & JUnit Tests | Backend & Edge Engineer | `🟢 Approved` |
| **Phase 0-B** | Liquid Glass Lock Screen, Project Edit UI, Recycle Bin UI, Lossless Reminder Cancel & JSON Import | Frontend & UX Engineer | `🟢 Approved` |
| **Phase 1-A** | Butler `AgentService` (Tool Calling, Two-Phase `PendingAction` State Machine, `UserMemory`, `ChatMessage`) | Backend & Edge Engineer | `🟢 Approved` |
| **Phase 1-B** | Global Slide-Over Butler Chat Drawer, Inline Diff Confirmation Cards & Memory Manager UI | Frontend & UX Engineer | `🟢 Approved` |
| **Phase 2** | Two-Way WeChat Official Sandbox Account Webhook (Signature Verify, Idempotency, `<200ms` Async Ack, Shared Session) | Backend & Edge Engineer | `🟢 Approved` |
| **Phase 3** | Proactive Butler Intelligence (Real Habit Profiling, Calendar Conflict Warnings & Smart Evening Review) | Full-Stack (Staged A -> B) | `⚪ Not Started` |

---

## Phase Delivery & Audit Records

### Phase 0-A: Backend & Edge Foundation Hardening
- **Status**: `🟢 Approved`
- **Files Created / Modified**:
  - Modified: `cloudflare-worker-relay.js`, `backend/src/main/java/com/example/backend/DataSeeder.java`, `entity/{Project,Task}.java`, `repository/{Project,Task}Repository.java`, `controller/{Project,Task,Ai}Controller.java`, `service/{WechatReminder,DailyBriefing}Service.java`, `src/test/java/com/example/backend/BackendApplicationTests.java`
  - Created: `controller/{Trash,Backup}Controller.java`, `service/BackupService.java`, `src/test/resources/application-test.properties`, `src/test/java/com/example/backend/{Phase0IntegrationTests,ApiAuthSecurityTests}.java`
- **Frozen API & Env Contracts**:
  - Env & Headers: `APP_ACCESS_TOKEN` (`Authorization: Bearer <token>`), `RELAY_SECRET` (`X-Relay-Secret` / `Upstash-Forward-X-Relay-Secret`, constant-time UTF-8 XOR check in Worker).
  - Edge Zero-SSRF: Push targets resolved strictly via built-in allowlist (`pushplus.plus`, `sctapi.ftqq.com/<alnum>.send`, `env.BARK_URL` or `https://api.day.app/<alnum>`); numeric `taskId` check before Redis key join.
  - Soft Delete & Trash: `DELETE /api/{projects,tasks}/{id}` (204 soft delete), `GET /api/trash` (`{ projects, tasks }`), `POST /api/{projects,tasks}/{id}/restore` (200), `DELETE /api/{projects,tasks}/{id}/permanent` (204). Active queries, briefings, and reminder promotion exclude soft-deleted tasks/projects.
  - Lossless Updates & Habit Fields: `DELETE /api/tasks/{id}/reminder` (200, clears `wechatRemindAt` only, preserves `description`), `PATCH /api/tasks/{id}` (200, Jackson 3 `JsonNode` true partial update); `Task` exposes `deletedAt`, `createdAt`, `completedAt`, `rescheduleCount` (pinned to `Asia/Shanghai`).
  - Backup Import: `POST /api/backup/import` accepts `{ projects, tasks }`, validates non-blank names/titles, maps old->new `projectId` atomically in one transaction, returns `{ importedProjects, importedTasks, projects, tasks }`.
  - Hygiene: Jackson 3 `tools.jackson.databind.ObjectMapper` throughout; external HTTP calls decoupled from DB transactions via `TransactionTemplate`.
- **Verification Summary**: `.\mvnw.cmd test` -> 9/9 passed (0 failures, 0 errors, H2 in-memory); `node --check cloudflare-worker-relay.js` (Node v24 ESM) -> exit 0.
- **Architect Audit Notes**: Approved (2027-01-02). Verified constant-time `APP_ACCESS_TOKEN` & Worker `X-Relay-Secret`, zero-SSRF allowlists, `TransactionTemplate` HTTP decoupling, Jackson 3 serialization, soft-delete isolation across CRUD/AI/briefings, lossless `PATCH` + `DELETE /reminder`, and 9/9 JUnit MockMvc tests + Worker ESM check.

---

### Phase 0-B: Frontend Foundation & Complete CRUD
- **Status**: `🟢 Approved`
- **Files Created / Modified**:
  - Created: `frontend/src/api.js`, `frontend/src/components/{LockScreen,ProjectEditModal,TrashModal}.jsx`
  - Modified: `frontend/src/App.jsx`, `frontend/src/App.css`
- **UI & Integration Summary**:
  - Auth & Lock Screen: Unified `apiFetch` (`Authorization: Bearer <token>` from `actiduo-access-token`, global 401 auto-lock), startup `GET /api/auth/status` check (zero-interruption bypass when `authRequired === false`), Apple Liquid Glass `LockScreen` (`POST /api/auth/verify`), and "锁定工作区" button in `/settings` when auth is enabled.
  - Lossless Updates: `/reminders` reminder cancel now calls `DELETE /api/tasks/{id}/reminder` (preserves `description`); board/timeline status transitions (`moveTask`) now call `PATCH /api/tasks/{id}` with `{ status }`.
  - Project Edit & Recycle Bin: Added project pill edit trigger + `ProjectEditModal` (`PUT /api/projects/{id}`); updated soft-delete copy and added topbar/settings Recycle Bin (`TrashModal`) calling `GET /api/trash`, `POST /api/{projects,tasks}/{id}/restore`, and confirmed `DELETE /api/{projects,tasks}/{id}/permanent`.
  - Backup Import: Added "导入 JSON" file picker next to "导出 JSON" in `/settings`, invoking `POST /api/backup/import` and refreshing active lists with imported counts toast.
- **Verification Summary**: `Set-Location frontend; npm run lint; if ($LASTEXITCODE -eq 0) { npm run build }` -> `oxlint` 0 warnings / 0 errors (7 files), `vite build` succeeded (21 modules).
- **Architect Audit Notes**: Approved (2027-01-02). Verified `apiFetch` Bearer injection & global `401` lock fallback, zero-friction免密 mode, Liquid Glass `LockScreen`, lossless `DELETE /reminder` & `PATCH` status transitions, `ProjectEditModal`, `TrashModal`, and JSON backup import (`oxlint` 0 warnings/errors + `vite build` pass).

---

### Phase 1-A: Butler Agent Core, Two-Phase PendingAction & Memory
- **Status**: `🟢 Approved`
- **Files Created / Modified**:
  - Created: `backend/src/main/java/com/example/backend/entity/{ChatMessage,UserMemory,PendingAction}.java`, `repository/{ChatMessage,UserMemory,PendingAction}Repository.java`, `service/{ButlerLlmClient,OpenAiButlerLlmClient,AgentService}.java`, `controller/AgentController.java`, `src/test/java/com/example/backend/ButlerAgentIntegrationTests.java`
  - Modified: `backend/src/test/java/com/example/backend/ApiAuthSecurityTests.java`
- **Frozen API & Env Contracts**:
  - Chat & History: `POST /api/agent/chat` (`{ message, channel }` -> `{ userMessage, assistantMessage, pendingActions, resolvedAction? }`, supports deterministic fast-path `"1"`/`"确认"` & `"2"`/`"取消"` without extra LLM calls); `GET /api/agent/messages?limit=50` -> `{ messages, pendingActions }`; `DELETE /api/agent/messages` -> `204`.
  - Two-Phase Proposals: `GET /api/agent/actions/pending` (lazily expires overdue proposals); `POST /api/agent/actions/{id}/confirm` -> `200` (`{ action, task, project?, assistantMessage }`); `POST /api/agent/actions/{id}/reject` -> `200` (`{ action, assistantMessage }`); repeat or expired (`>15m`) returns `409 Conflict`.
  - Memory CRUD: `GET /api/agent/memories`, `POST /api/agent/memories` (`{ category, content }`, case-insensitive dedup & 50-item cap -> `201`), `DELETE /api/agent/memories/{id}` (`204`/`404`).
  - Tools & Hygiene: Read-only (`query_tasks`, `check_schedule_conflicts`, `get_habit_insights`, `list_user_memories`), memory (`save_user_memory`), proposal-only mutations (`propose_{create,update,complete,trash}_task`, `propose_{update,trash}_project`, max 4 rounds). Jackson 3 `ObjectMapper`, `Asia/Shanghai` timestamps, HTTP decoupled from DB via `TransactionTemplate`, all `/api/agent/**` protected by `ApiAuthFilter`.
- **Verification Summary**: `Set-Location backend; .\mvnw.cmd test` -> 14/14 passed (0 failures, 0 errors, H2 in-memory + stubbed `ButlerLlmClient`, zero external network).
- **Architect Audit Notes**: Approved (2027-01-02). Verified strict two-phase mutation isolation (`PendingAction` 15m TTL, `409` idempotency, zero pre-confirm DB writes), deterministic `"1"`/`"2"` shortcut path, `TransactionTemplate` decoupling of LLM/QStash/Redis HTTP calls, `UserMemory` 50-cap dedup, and 14/14 JUnit MockMvc tests.

---

### Phase 1-B: Global Butler Chat Drawer, Diff Cards & Memory UI
- **Status**: `🟢 Approved`
- **Files Created / Modified**:
  - Created: `frontend/src/components/{ButlerDrawer,PendingActionCard,MemoryManagerPanel}.jsx`
  - Modified: `frontend/src/App.jsx`, `frontend/src/App.css`
- **UI & Integration Summary**:
  - Global Butler Drawer: Added topbar "AI 管家" button with `tabular-nums` pending action badge (`GET /api/agent/actions/pending`), global `⌘J` / `Ctrl+J` toggle and `Esc` close, cross-channel chat stream (`GET /api/agent/messages?limit=50` with `Web`/`微信` channel micro-tags), clear history (`DELETE /api/agent/messages`), quick prompt chips, and 1px Border Beam composer (`POST /api/agent/chat`).
  - Inline Two-Phase Diff Cards: `PendingActionCard` parses `beforeJson`/`afterJson` into structured Before → After field diffs with action badges and remaining TTL; Confirm (`POST /api/agent/actions/{id}/confirm`) or chat shortcut `resolvedAction` immediately refreshes active workspace projects/tasks (`refreshActiveLists()`); handles `409 Conflict` gracefully by reloading latest state.
  - Memory Manager UI: Added "记忆库" tab inside the drawer (and direct link in `/settings`) supporting category filtering (`HABIT`/`PREFERENCE`/`SCHEDULE`/`GENERAL`), manual creation (`POST /api/agent/memories`), and one-click deletion (`DELETE /api/agent/memories/{id}`).
- **Verification Summary**: `Set-Location frontend; npm run lint; if ($LASTEXITCODE -eq 0) { npm run build }` -> `oxlint` 0 warnings / 0 errors (10 files), `vite build` succeeded (24 modules).
- **Architect Audit Notes**: Approved (2027-01-03). Verified `⌘J` global drawer, `Web`/`微信` channel tags, `PendingActionCard` field diffs + `409` conflict recovery + live workspace sync, and `MemoryManagerPanel` CRUD (`oxlint` 0 warnings/errors + `vite build` pass). Follow-up UX polish queued for GFM table rendering, background reply toast, and fixed-center navbar.

---

### Phase 2: Two-Way WeChat Official Sandbox Account Webhook
- **Status**: `🟢 Approved`
- **Files Created / Modified**:
  - Created: `backend/src/main/java/com/example/backend/service/{WechatMpClient,WechatMpService,WechatWebhookService}.java`, `controller/WechatWebhookController.java`, `src/test/java/com/example/backend/WechatWebhookIntegrationTests.java`
  - Modified: `backend/src/main/resources/application.properties`, `backend/src/test/resources/application-test.properties`
- **Frozen API & Env Contracts**:
  - Env Properties: `wechat.mp.app-id` (`WECHAT_MP_APP_ID`), `wechat.mp.app-secret` (`WECHAT_MP_APP_SECRET`), `wechat.mp.token` (`WECHAT_MP_TOKEN`), `wechat.mp.allowed-openids` (`WECHAT_ALLOWED_OPENIDS`).
  - Webhook Endpoints (exempt from Bearer auth, zero-trust SHA-1 verified):
    - `GET /api/wechat/webhook`: returns `503` if `WECHAT_MP_TOKEN` unset, `403` on constant-time SHA-1 mismatch, `200` echoing `echostr` on valid signature.
    - `POST /api/wechat/webhook`: SHA-1 verify -> XXE-hardened XML parse (`disallow-doctype-decl`, external entities disabled; `400` on malicious/invalid XML) -> OpenID whitelist check (non-whitelisted silently returns `"success"` with masked WARN log, zero DB/LLM touch) -> atomic `MsgId` 10m TTL dedup -> bounded `ThreadPoolExecutor` async dispatch (`< 200ms` `"success"` Ack) calling `agentService.chat(content, "WECHAT")` and `WechatMpService.sendCustomTextMessage(...)`.
  - Status Endpoint (protected by `ApiAuthFilter`): `GET /api/wechat/mp/status` -> `{ configured, webhookTokenConfigured, appIdConfigured, whitelistConfigured }` (zero secret leakage).
  - Outbound Client: `WechatMpService` pins `https://api.weixin.qq.com` (zero SSRF), caches `access_token` (5m early refresh + lock), chunks long replies, retries once on `40001`/`42001`, uses Jackson 3 `ObjectMapper`.
- **Verification Summary**: `Set-Location backend; .\mvnw.cmd test` -> 18/18 passed (0 failures, 0 errors, H2 in-memory + stubbed LLM/WeChat clients, zero external network).
- **Architect Audit Notes**: Approved (2027-01-03). Verified constant-time SHA-1 signature check, `503` guard when unconfigured, XXE-hardened XML parser, OpenID whitelist isolation, 10m `MsgId` dedup, `<200ms` async Ack, locked `api.weixin.qq.com` outbound client with token refresh/chunking, and 18/18 JUnit MockMvc tests.

---

### Phase 3: Proactive Butler Intelligence (Habit Profiling, Conflict Warnings & Evening Review)
- **Status**: `⚪ Not Started`
- **Files Created / Modified**: *(to be filled by Full-Stack Engineers)*
- **Frozen API / UI Summary**: *(to be filled by Full-Stack Engineers)*
- **Verification Summary**: *(to be filled by Full-Stack Engineers)*
- **Architect Audit Notes**: *(reserved for Principal Architect)*
