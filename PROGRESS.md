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
| **Phase 0-B** | Liquid Glass Lock Screen, Project Edit UI, Recycle Bin UI, Lossless Reminder Cancel & JSON Import | Frontend & UX Engineer | `⚪ Not Started` |
| **Phase 1-A** | Butler `AgentService` (Tool Calling, Two-Phase `PendingAction` State Machine, `UserMemory`, `ChatMessage`) | Backend & Edge Engineer | `⚪ Not Started` |
| **Phase 1-B** | Global Slide-Over Butler Chat Drawer, Inline Diff Confirmation Cards & Memory Manager UI | Frontend & UX Engineer | `⚪ Not Started` |
| **Phase 2** | Two-Way WeChat Official Sandbox Account Webhook (Signature Verify, Idempotency, `<200ms` Async Ack, Shared Session) | Backend & Edge Engineer | `⚪ Not Started` |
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
- **Status**: `⚪ Not Started`
- **Files Created / Modified**: *(to be filled by Frontend & UX Engineer)*
- **UI & Integration Summary**: *(to be filled by Frontend & UX Engineer)*
- **Verification Summary**: *(to be filled by Frontend & UX Engineer)*
- **Architect Audit Notes**: *(reserved for Principal Architect)*
