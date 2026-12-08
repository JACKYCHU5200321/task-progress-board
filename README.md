# ActiDuo — 智能任务看板与云端双通道管家

**ActiDuo** 是一款全栈任务管理与云端离线提醒应用，采用 **Apple Liquid Glass（液态玻璃）** 浅/深双主题界面与 PWA 移动端体验。支持多项目看板管理、自然语言 AI 批量建任务、**AI 私人管家每日早报（含实时天气与逾期/进行中/即将到期分类）**，以及电脑关机后仍能准时触达的 **微信（PushPlus）+ Bark（iOS 原生推送）双通道云端提醒**。

---

## ✨ 核心功能

- **多视图任务工作台（完整 CRUD）**
  - 支持 **主页 / 看板 / 时间轴 / 提醒中心 / 设置** 五大视图切换。
  - 项目（`Project`）与任务（`Task`）一对多关联，支持新建、编辑、状态流转（待办 → 进行中 → 已完成）、截止日期预警与级联删除。
- **AI 智能助手（硅基流动 `DeepSeek-V4.1-Flash`）**
  - **自然语言批量建任务**：输入一句话（含多个事项、截止时间、提醒时间与备注），自动拆解并归类到对应项目，同时预约云端提醒。
  - **AI 私人管家每日早报**：接入免费免 Key 的 **Open-Meteo** 实时天气接口，按北京时间自动将任务分为 **⚠️ 已逾期 / 🔥 进行中 / ⏳ 7天内到期 / 🌱 远期待办**（精确计算星期几），生成温暖紧凑的每日早安简报与行动建议。
- **云端离线双通道提醒（7×24 小时在线）**
  - **PushPlus（微信）+ Bark（iOS 原生推送）** 双通道同步送达，Bark 永不休眠且支持自定义 ActiDuo 推送图标。
  - 结合 **Upstash QStash + Upstash Redis + Cloudflare Worker** 实现 **>7 天远期提醒自动接力**、版本号防重复与任务修改/删除时的云端自动撤回。
- **Apple Liquid Glass 液态玻璃 UI & PWA**
  - 四向柔光流体背景 + 高饱和毛玻璃折射 + 顶部高光镜面描边，支持浅色冰透玻璃 / 深色黑曜石玻璃一键切换。
  - 完整移动端响应式适配与 PWA 配置（`manifest.json` + `apple-touch-icon.png`），支持 iPhone Safari「添加到主屏幕」作为桌面 App 使用。

---

## 🏗 系统架构

```mermaid
flowchart LR
    User["浏览器 / iPhone PWA"] -->|HTTPS| Pages["Cloudflare Pages<br/>React 19 + Vite 8"]
    Pages -->|REST API| Render["Render (Docker)<br/>Spring Boot 4 + Java 25"]
    Render -->|JPA| Neon["Neon PostgreSQL<br/>(本地默认 H2)"]
    Render -->|定时调度| QStash["Upstash QStash"]
    Render -->|版本号 & 早报快照| Redis["Upstash Redis"]
    Render -->|AI 解析 / 早报| AI["SiliconFlow AI<br/>DeepSeek-V4.1-Flash"]
    Render -->|实时天气| Weather["Open-Meteo API"]
    QStash -->|到期唤醒 / 每日 Cron| Worker["Cloudflare Worker<br/>(actiduo-relay)"]
    Worker -->|读取快照 & 校验版本| Redis
    Worker -->|生成早报| AI
    Worker -->|查询天气| Weather
    Worker -->|双通道推送| PushPlus["PushPlus 微信推送"]
    Worker -->|双通道推送| Bark["Bark iOS 原生推送"]
```

---

## 🛠 技术栈

| 层级 | 技术选型 |
|------|----------|
| 前端 | React 19, Vite 8, 原生 CSS（Liquid Glass + 响应式 + PWA） |
| 后端 | Spring Boot 4.1, Java 25, Spring Web MVC, Spring Data JPA |
| 数据库 | 本地开发：H2 文件库；生产环境：Neon Serverless PostgreSQL |
| 云端调度与缓存 | Upstash QStash（延迟队列 & Cron）, Upstash Redis（REST API） |
| 边缘计算 | Cloudflare Workers（远期接力、版本校验、离线早报分发） |
| AI 与天气 | SiliconFlow OpenAI 兼容接口（`deepseek-ai/DeepSeek-V4.1-Flash`）, Open-Meteo |
| 消息推送 | PushPlus（微信）+ Bark（iOS APNs 原生推送） |
| 部署与 CI/CD | GitHub `main` 自动触发 Render（Docker）与 Cloudflare Pages 部署 |

---

## 📡 RESTful API（完整 CRUD + AI + 早报）

| 模块 | Method | Endpoint | 说明 |
|------|--------|----------|------|
| 健康检查 | `GET` | `/api/health` | 云端探活接口 |
| 项目 CRUD | `GET` | `/api/projects` | 查询全部项目 |
| 项目 CRUD | `GET` | `/api/projects/{id}` | 查询单个项目 |
| 项目 CRUD | `POST` | `/api/projects` | 新建项目 |
| 项目 CRUD | `PUT` | `/api/projects/{id}` | 更新项目名称/图标 |
| 项目 CRUD | `DELETE` | `/api/projects/{id}` | 删除项目并级联撤回其下云端提醒 |
| 任务 CRUD | `GET` | `/api/tasks?projectId=` | 查询任务列表（支持按项目筛选） |
| 任务 CRUD | `GET` | `/api/tasks/{id}` | 查询单个任务 |
| 任务 CRUD | `POST` | `/api/tasks` | 创建任务并自动同步云端提醒与早报快照 |
| 任务 CRUD | `PUT` | `/api/tasks/{id}` | 更新任务并同步重排/撤回云端提醒 |
| 任务 CRUD | `DELETE` | `/api/tasks/{id}` | 删除任务并撤回云端提醒 |
| 提醒状态 | `GET` | `/api/tasks/reminder-config` | 查询微信与 Bark 双通道配置状态 |
| 远期同步 | `POST` | `/api/tasks/sync-reminders` | 手动触发推进进入 7 天窗口的远期提醒 |
| AI 解析 | `POST` | `/api/ai/parse-task` | 自然语言拆解为结构化任务列表 |
| 每日早报 | `GET` | `/api/ai/briefing/config` | 获取每日早报开关、时间与城市配置 |
| 每日早报 | `PUT` | `/api/ai/briefing/config` | 更新每日早报配置并重建唯一 QStash Cron |
| 每日早报 | `POST` | `/api/ai/briefing/run` | 立即生成早报预览或试发至微信 + Bark |

---

## 🔄 SDLC（软件开发生命周期）实践

本项目完整落地了标准 SDLC 6 大阶段：
1. **需求分析（Planning）**：围绕跨端任务看板、离线准点提醒、AI 管家早报与全免费云架构梳理核心需求。
2. **系统设计（Design）**：采用前后端分离与 Serverless 边缘接力架构，设计 `Project` / `Task` 实体关系与液态玻璃 UI 规范。
3. **编码实现（Implementation）**：遵循 `Controller → Service → Repository → Entity` 分层结构，代码与敏感密钥严格隔离。
4. **测试验证（Testing）**：每次变更执行 Maven 编译、`oxlint` 静态检查、`vite build` 构建及线上端到端联调。
5. **持续部署（Deployment）**：GitHub 推送自动触发 Render 容器后端与 Cloudflare Pages 前端发布。
6. **运维迭代（Maintenance）**：根据真实线上运行反馈持续排查并修复了容器 UTC 时区偏移、Hibernate 懒加载事务、QStash 失败重试去重、模型加速与 Bark 防休眠双通道等问题。

---

## 🚀 本地运行与环境变量配置

### 前置依赖
- Node.js 20+ & npm
- JDK 25（或兼容版本）

### 1. 配置本地密钥（可选）
在 `backend/src/main/resources/` 下新建 `application-local.properties`（已在 `.gitignore` 中忽略，不会上传到 GitHub）：

```properties
# 云端定时提醒（Upstash QStash + Upstash Redis + Cloudflare Worker）
reminder.qstash.token=YOUR_QSTASH_TOKEN
reminder.qstash.base-url=https://qstash-eu-central-1.upstash.io
reminder.qstash.relay-url=https://your-worker.workers.dev
reminder.redis.rest-url=https://your-redis.upstash.io
reminder.redis.rest-token=YOUR_REDIS_TOKEN

# 双通道推送（PushPlus 微信 + Bark iOS）
reminder.wechat.provider=pushplus
reminder.wechat.channel=wechat
reminder.wechat.token=YOUR_PUSHPLUS_TOKEN
reminder.bark.url=https://api.day.app/YOUR_BARK_KEY
reminder.bark.icon=https://your-frontend.pages.dev/actiduo-icon.png

# AI 智能助手（硅基流动 SiliconFlow）
ai.api-key=YOUR_SILICONFLOW_API_KEY
ai.base-url=https://api.siliconflow.cn/v1/chat/completions
ai.model=deepseek-ai/DeepSeek-V4.1-Flash
```

### 2. 启动后端
```bash
cd backend
./mvnw spring-boot:run
```
后端默认监听 `http://localhost:8080`（H2 控制台：`http://localhost:8080/h2-console`，JDBC URL：`jdbc:h2:file:./data/kanban`）。

### 3. 启动前端
```bash
cd frontend
npm install
npm run dev
```
浏览器访问 `http://localhost:5173`。

---

## 📁 目录结构

```text
kanban-fullstack/
├── Dockerfile                      # 根目录 Docker 构建配置（云端部署）
├── cloudflare-worker-relay.js      # Cloudflare Worker：远期接力、版本校验与离线早报双通道推送
├── backend/                        # Spring Boot 后端服务
│   ├── Dockerfile
│   └── src/main/java/com/example/backend/
│       ├── config/                 # CORS 跨域配置
│       ├── controller/             # Task / Project / AI / Health REST 控制器
│       ├── entity/                 # Project, Task JPA 实体
│       ├── repository/             # Spring Data JPA 仓库
│       ├── service/                # AI 助手、云端提醒调度、每日管家早报服务
│       └── DataSeeder.java         # 首次启动示例数据初始化
└── frontend/                       # React 19 + Vite 8 前端应用
    ├── index.html                  # PWA 与图标元信息
    ├── public/                     # actiduo-icon.png, apple-touch-icon.png, manifest.json
    └── src/
        ├── App.jsx                 # 主应用逻辑与五大视图
        └── App.css                 # Apple Liquid Glass 浅/深双主题与移动端响应式样式
```
