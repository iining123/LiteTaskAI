# LiteTask AI

LiteTask AI is a lightweight collaborative task management platform designed to address inefficient team communication and information overload in small teams and organizations.

This system aims to strike a balance between usability and functionality by providing issue management, team collaboration, notifications, activity tracking, and local GenAI assistance within a simple and user-friendly interface.

The original LiteTask AI was developed by COMP9900 26T2 H19A Group Cake (`9900-h19a-cake`).
COMP9900 26T3 F11D Group Almond (`9900-f11d-almond`) built on that codebase and improved the system to meet the updated project requirements.

## Course repository (GitLab)

Official capstone project on UNSW CSE GitLab:

- **Web:** [9900-f11d-almond/project](https://gitlab.cse.unsw.edu.au/coursework/comp3900/26t3/capstone-projects/9900-f11d-almond/project)
- **HTTPS:** `https://gitlab.cse.unsw.edu.au/coursework/comp3900/26t3/capstone-projects/9900-f11d-almond/project.git`
- **SSH:** `git@gitlab.cse.unsw.edu.au:coursework/comp3900/26t3/capstone-projects/9900-f11d-almond/project.git`

### Clone

```bash
git clone --branch v1.0.2 https://gitlab.cse.unsw.edu.au/coursework/comp3900/26t3/capstone-projects/9900-f11d-almond/project.git litetask
cd litetask
```

## Main features (MVPs)

- User registration, login, profiles, and skills
- Workspace, project, and member management
- Kanban boards with drag-and-drop task updates
- Task assignees, priorities, labels, deadlines, comments, and activity history
- Notifications and inbox
- AI task generation, breakdown, summaries, and next-step suggestions
- Project-aware AI Assistant with streaming responses and confirmation before proposed task changes are applied
- Project document uploads, indexing, and retrieval (RAG), with source citations in AI answers
- AI Usage dashboard with request history, token usage, and workspace quotas. Workspace owners and admins can manage member token limits.

## Architecture

```mermaid
flowchart LR
    U["User"] --> F["React Frontend<br/>Docker :3000 / Vite :5173"]
    F --> G["API Gateway<br/>:8080"]
    G --> I["Identity Service<br/>:8081"]
    G --> C["Core Service<br/>:8082"]
    G --> N["Infrastructure Service<br/>:8083"]
    G --> A["AI Service<br/>:8084"]
    G --> O["AI Orchestrator<br/>Python :8000"]
    G --> B["Billing Service<br/>Python :8085"]
    O --> C
    O -->|Document retrieval| A
    I --> D[("PostgreSQL + pgvector")]
    C --> D
    N --> D
    A --> D
    O --> D
    B --> D
    I --> R[("Redis")]
    O --> R
    B --> R
    C --> Q["RabbitMQ"]
    N --> Q
    A --> Q
    O -->|Usage events| Q
    Q --> B
    N --> S["MinIO / AWS S3"]
    A --> M["Ollama / OpenAI-compatible API"]
    O --> K["DeepSeek API"]
```

See the [Backend README](backend/README.md) for service responsibilities and detailed architecture.

## Technology Stack

| Area | Technologies |
|---|---|
| Frontend | React 19, TypeScript, Vite 8, Ant Design, dnd-kit |
| Backend | Java 21, Spring Boot 3.5, Spring Cloud Gateway, Maven, Python 3.12, FastAPI |
| Data | PostgreSQL 16, pgvector, Redis 8, Flyway, MyBatis-Plus |
| Infrastructure | RabbitMQ, Nacos, MinIO, MailHog, Docker Compose |
| AI | DeepSeek API, Spring AI, Ollama, Gemma 4 E2B, Nomic Embed, OpenAI-compatible APIs |
| Testing | Vitest, pytest, Testcontainers, Bruno |

## Repository Structure

```text
.
├── frontend/          # React web application
├── backend/           # Java and Python services and shared modules
│   ├── scripts/       # Local startup and verification scripts
│   └── docs/          # API, AI, RAG, database, and deployment guides
├── scripts/
│   └── package-delivery.sh # Build the release archives
├── .github/workflows/ # GitHub Actions workflows
└── DEPLOY.md          # Docker installation and verification
```

## Getting Started (local development)

### Prerequisites

- Git
- Docker Desktop with Docker Compose 2.20+
- Java 21
- Maven 3.9+
- Node.js 20.19+ or 22.12+
- Bash and `curl`

Use the [GitLab clone instructions](#clone) to get the `9900-f11d-almond` course repository.

### 1. Start everything with Docker

Follow the [Installation Manual](DEPLOY.md) to configure and start LiteTask with Docker.
Steps 2 and 3 cover manual development setup.

### 2. Start the backend manually

On macOS, use the verified launcher:

```bash
cd backend
./scripts/dev-all-up-mac.sh
```

It starts the infrastructure, local Ollama models, and all five backend services, then runs health and gateway checks. The first run downloads about 7.5 GB of AI model data.

For Linux with an NVIDIA GPU:

```bash
cd backend
chmod +x scripts/*.sh
./scripts/dev-all-up.sh
```

See the [Backend README](backend/README.md) for manual startup and external OpenAI-compatible provider options.

### 3. Start the frontend manually

Open another terminal from the repository root:

```bash
cd frontend
npm ci
npm run dev
```

Open [http://localhost:5173](http://localhost:5173).

### Useful local URLs

| Service | URL |
|---|---|
| Web application | [http://localhost:5173](http://localhost:5173) |
| API Gateway | [http://localhost:8080](http://localhost:8080) |
| Swagger UI | [http://localhost:8080/swagger-ui.html](http://localhost:8080/swagger-ui.html) |
| Nacos | [http://localhost:8848/nacos](http://localhost:8848/nacos) |
| MailHog | [http://localhost:8025](http://localhost:8025) |
| Ollama | [http://localhost:11434](http://localhost:11434) |

### Stop local services

```bash
cd backend
bash scripts/dev-services-down.sh
bash scripts/dev-down.sh
docker stop litetask-ollama
```

## Seed Demo Data For testing

After LiteTask is running in Docker, run these PowerShell commands from the repository root. The examples use the default gateway port `8080`.

### Fresh demo accounts

Choose passwords for the owner (`p5.demo@example.test`) and the member (`bob.demo@example.test`). The seed command registers both accounts and adds the member to the workspace and the demo project.

```powershell
$env:AI_DEMO_TOKEN = $null
$env:AI_DEMO_EMAIL = 'p5.demo@example.test'
$env:AI_DEMO_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host 'Enter a password for the demo workspace owner' -AsSecureString)).Password
$env:AI_DEMO_MEMBER_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host 'Enter a password for the demo project member' -AsSecureString)).Password
python .\backend\scripts\ai_demo.py seed --register --skip-age --register-project-member bob.demo@example.test
$env:AI_DEMO_PASSWORD = $null
$env:AI_DEMO_MEMBER_PASSWORD = $null
```

Sign in at [http://localhost:3000](http://localhost:3000) to open **P5 Demo A** and its **P5 Demo A Risk Workflow** project. The project contains five sample tasks, a blocker comment, and two documents for AI search. A newly added Bob joins the workspace as a **Member** and the project as a **Developer**. With `--skip-age`, the stale-risk task still needs a timestamp adjustment before it can demonstrate that risk. See the [demo data guide](backend/docs/deploy/demo-a-p5.md#seed-five-risk-scenarios-and-two-documents).

## AI Models

The default Docker deployment uses these models and services.

- **DeepSeek API (`deepseek-flash`)** powers the AI Assistant through `ai-orchestrator`, including planning, agent responses, summaries, and conversation memory. Set `DEEPSEEK_API_KEY` in `.env.delivery`. [Installation Manual](DEPLOY.md#2-settings)
- **Ollama (`gemma4-e2b-128k`)** runs locally for chat and text generation in the Java `ai-service`.
- **Ollama (`nomic-embed-text`)** generates 768-dimensional embeddings. PostgreSQL with pgvector stores and searches those embeddings for project document retrieval.

The Java `ai-service` can also use an OpenAI-compatible provider through environment variables. [Ollama and Gemma guide](backend/docs/ai/ollama-gemma.md)

## AI Test Prompts

Seed the demo data above, select **P5 Demo A Risk Workflow** in AI Assistant, and
use the prompts in the [manual acceptance guide](backend/docs/testing/manual-acceptance.md).
It includes expected results for Progress, Risk, Knowledge, task confirmation,
conversation memory, History and AI Usage. Model wording can vary; verify facts,
citations and action states rather than matching the answer word for word.

## Testing

Run commands from the stated directory. Keep the full repository checkout:
frontend and Python tests use shared fixtures in `backend/contracts/fixtures/`.
Local Python checks and the demo seed script require Python 3.12+; this is separate
from the Docker-only installation, which does not require host Python.

Frontend checks (from the repository root):

```bash
cd frontend
npm ci
npm run lint
npm test
npm run build
```

Java checks (from the repository root, in a new terminal):

```bash
cd backend
mvn test
mvn -Pintegration-tests verify
bash scripts/smoke-gateway.sh
```

The smoke command requires the live Java development stack. The Maven integration
profile uses isolated Testcontainers; some default Maven tests also need Docker.

Python checks: create a separate virtual environment for each service, activate
it, install `.[dev]`, and run its existing checks. For example, from the repository
root in Bash:

```bash
cd backend/ai-orchestrator
python -m venv .venv
source .venv/bin/activate
python -m pip install -e ".[dev]"
python -m pytest -ra
python -m mypy
deactivate
cd ../billing-service
python -m venv .venv
source .venv/bin/activate
python -m pip install -e ".[dev]"
python -m pytest -ra
python -m mypy
python -m ruff check .
```

On Windows PowerShell, activate each environment with `.\.venv\Scripts\Activate.ps1`
instead of `source .venv/bin/activate`. Review the skip summary: without dedicated
test services, a passing pytest run does not mean all integration tests ran.

Demo-script checks (from the repository root):

```bash
python -m unittest discover -s backend/scripts/tests -v
```

See the [testing guide](backend/docs/testing/README.md) for dedicated dependency
settings, test scope and CI gates, the [manual acceptance guide](backend/docs/testing/manual-acceptance.md)
for browser checks, and the [Bruno guide](backend/integration-tests/bruno/README.md)
for API integration tests. Test counts are not code-coverage percentages.

The project's CI configuration is available in [GitLab CI/CD](.gitlab-ci.yml) and [GitHub Actions](.github/workflows/production-ci-cd.yml).

## Documentation

| Document | Purpose |
|---|---|
| [Backend README](backend/README.md) | Backend setup, architecture, and services |
| [Backend Testing Guide](backend/docs/testing/README.md) | Unit, integration, smoke, Bruno, and live AI tests |
| [Demo Script](backend/demo-script.md) | Manual backend API walkthrough using Swagger UI or `curl`, with its own sample accounts and data |
| [Swagger Guide](backend/docs/api/swagger.md) | API documentation and JWT authorization |
| [Bruno Tests](backend/integration-tests/bruno/README.md) | API integration-test workflow |
| [AI Setup](backend/docs/ai/ollama-gemma.md) | Ollama and Gemma model configuration |
| [RAG Guide](backend/docs/rag/README.md) | Retrieval and indexing design |
| [Deployment Guide](backend/docs/deploy/README.md) | Local and production configuration |

## Team

COMP9900 26T3 F11D Group Almond (`9900-f11d-almond`).

## License

This project is licensed under the [GNU Affero General Public License v3.0](backend/LICENSE).
