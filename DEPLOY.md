# Deploying LiteTask

This guide installs one LiteTask release on a single machine with Docker. The whole system (website,
gateway, backend services, AI assistant, billing, databases, a local language model) runs as 16
containers started by one command. You do not need Java, Node.js or Python on the machine.

There are two ways to get the release:

- **A. From the Git repository** (section 3): clone the release tag or assessment branch and let Docker
  build the images on your machine. Needs access to the repository and the internet.
- **B. From an offline package** (section 4): load prebuilt images from an archive. Use it when the
  machine cannot reach the repository.

Both end with the same running system; sections 5 to 8 apply to both.

## 1. Requirements

| | |
|---|---|
| Docker | Docker Engine 24 or newer with Compose v2.24.4 or newer (`docker compose version`). On macOS and Windows, Docker Desktop. |
| Memory for Docker | **at least 12 GB, 16 GB recommended.** The system used 10.3 GB once the local model had loaded. Docker Desktop often defaults to 8 GB: raise it under Settings → Resources → Memory. |
| Disk | about 25 GB free: 5 GB of images, 5 GB of data (mostly the local models), plus build cache. |
| Ports | 3000 (website) and 8080 (API gateway) free on the host; 9000, 9001, 1025 and 8025 are also used. |
| Network | Internet access on first start to download the local Ollama chat and embedding models, and during AI Assistant use to reach the DeepSeek API. |
| Account | a DeepSeek API key for the AI assistant. |
| Git | for way A only. |

## 2. Settings

Both ways use a private `.env.delivery` file in the deployment folder (the repository root for way A).
After obtaining that folder, copy the template for a fresh installation:

```bash
cp .env.delivery.example .env.delivery
```

Open `.env.delivery`. For a fresh local installation, keep the prefilled service passwords and JWT
signing secret. Replace the blank `DEEPSEEK_API_KEY` value with your valid DeepSeek API key:

```dotenv
DEEPSEEK_API_KEY=sk-5c88b32f402b4474a68439f4b11fcbb4
```

Keep the template's `LITETASK_IMAGE_TAG` for a source build. For a prebuilt package, use the tag listed
in `IMAGES`.

> **For an existing installation**, keep the `.env.delivery` and credentials used to initialise its
> data. Update `DEEPSEEK_API_KEY` in that file as needed.

Keep `.env.delivery` private: it holds every password and the API key. Git ignores it.

## 3. Way A: from the Git repository

Choose one of the clone methods below for the `v1.0.2` release. These commands require the tag to
be available on GitLab. To install from the assessment branch after the final changes have been
merged, replace `--branch v1.0.2` with `--branch main` in the command you use.

**HTTPS**

Use a GitLab personal access token with `read_repository` permission if Git asks for a password.

```bash
git clone --branch v1.0.2 'https://gitlab.cse.unsw.edu.au/coursework/comp3900/26t3/capstone-projects/9900-f11d-almond/project.git' litetask
```

**SSH**

Use an SSH key registered with your UNSW CSE GitLab account.

```bash
git clone --branch v1.0.2 'git@gitlab.cse.unsw.edu.au:coursework/comp3900/26t3/capstone-projects/9900-f11d-almond/project.git' litetask
```

Enter the cloned directory with `cd litetask`.
Complete the settings in [section 2](#2-settings) before running the startup command.

```bash
docker compose -f docker-compose.yml -f docker-compose.delivery.yml --env-file .env.delivery \
  up -d --build --wait --wait-timeout 1800
```

Cloning a tag checks out a fixed release in detached HEAD state. For instructions on installing a
new release, see [section 7.5](#75-upgrade-to-a-new-release).

`--build` builds the eight LiteTask images on your machine, so they always match its CPU. The first
build downloads the Java, Node.js and Python dependencies and takes several minutes. Continue with
section 5.

## 4. Way B: from an offline package

You receive:

```
litetask-images-<version>.tar.gz   every container image of the release
litetask-<version>/                deployment folder (this guide is inside it)
litetask-source-<version>.tar.gz   full source code, for reference; not needed to run
SHA256SUMS                         checksums of the two archives
```

The images are built for one CPU architecture, normally x86-64 (`linux/amd64`); the deployment folder's
`IMAGES` file lists them. Check that it matches the machine (`uname -m`: `x86_64` or `aarch64`/`arm64`).

```bash
shasum -a 256 -c SHA256SUMS                       # both archives must report OK
docker load -i litetask-images-<version>.tar.gz   # a few minutes
cd litetask-<version>
```

Complete the settings in [section 2](#2-settings), using the image tag listed in `IMAGES`.

```bash
docker compose -f docker-compose.yml -f docker-compose.delivery.yml --env-file .env.delivery \
  up -d --no-build --wait --wait-timeout 1800
```

`docker images 'litetask/*'` should list eight LiteTask images tagged with the release version.

## 5. The first start

The first start downloads the Ollama chat and embedding models and creates the databases. In our test it
took about 16 minutes on a 5 MB/s connection, most of it the download. The command returns when every
service reports healthy, or names the one that did not. Later starts take about one minute.

If a required setting is missing, Compose stops before starting anything and names it, for example
`required variable POSTGRES_PASSWORD is missing a value`.

## 6. Check that it works

To save typing, define once in your shell (from the deployment folder):

```bash
alias lt='docker compose -f docker-compose.yml -f docker-compose.delivery.yml --env-file .env.delivery'
```

1. `lt ps -a` lists every service as `Up` and `(healthy)`, except `mailhog` (no health check) and
   `ollama-init`, which has `Exited (0)` after preparing the models.
2. `curl -fsS http://localhost:8080/actuator/health` returns `{"status":"UP",...}`.
3. Open `http://localhost:3000`, register an account, create a workspace and a project, and add a task.
4. Open the AI assistant and ask "What tasks are in this project?". An answer naming the task, after
   a few seconds, confirms the assistant, the DeepSeek key and the billing service.
5. Open a task and click **Summarize Task** under **AI Task Summary**. This runs the Progress agent
   in `ai-orchestrator` using the DeepSeek API (`deepseek-flash`). Check that the summary reflects
   the task description and any discussion.
6. Open the project's Documents tab, upload a small supported document and wait for indexing.
   Ask the AI Assistant a specific question about the document. The Java `ai-service` uses Ollama's
   local `nomic-embed-text` model to embed documents and search queries for retrieval. The Knowledge
   agent uses DeepSeek to answer from the retrieved passages. Open the citation to check the source.
7. Refresh the AI Assistant, reopen the same conversation from History and check that saved
   answers, sources and task confirmation outcomes return. New generated agent explanations
   should be in English; original names, quotations and existing history are preserved.

| Address | What |
|---|---|
| `http://localhost:3000` | LiteTask website |
| `http://localhost:8080` | API gateway (the website calls it through `/api`) |
| `http://localhost:9001` | MinIO console (stored files); user `litetask_minio`, password `MINIO_ROOT_PASSWORD` |
| `http://localhost:8025` | MailHog, which catches every email the system sends; nothing is delivered outside |

Databases, Redis, RabbitMQ, Nacos, Ollama and the internal services are reachable only inside the
Docker network. Put a reverse proxy with HTTPS in front of port 3000 before exposing the system to
the internet, and close 8080, 9000, 9001, 1025 and 8025 on the firewall if they are not needed.

## 7. Operate

All commands run from the deployment folder with the `lt` alias of section 6. The stack's Compose
project is always named `litetask`, whatever the folder is called.

### 7.1 Stop and start

```bash
lt stop                  # stop, keep everything
lt start                 # start again
lt down                  # remove the containers; data is kept
lt up -d --no-build --wait
```

### 7.2 Logs

```bash
lt logs -f ai-orchestrator           # one service; Ctrl+C to leave
lt logs --since 10m                  # everything of the last ten minutes
```

The Java services also write log files to `backend/logs/docker/dev/`.

### 7.3 Data and backup

All data lives under `backend/infra/data/` in the deployment folder (PostgreSQL, Redis, RabbitMQ,
MinIO files, Nacos, Ollama models). To back up, stop the system and copy that folder:

```bash
lt stop
tar -czf litetask-data-$(date +%Y%m%d).tar.gz backend/infra/data
lt start
```

Keep the backup together with the `.env.delivery` it was made with; the passwords belong to the data.
The models (4.5 GB) can be left out of a backup with `--exclude backend/infra/data/ollama`; they are
downloaded again on the next start.

### 7.4 Start over (deletes all data)

If you came directly to this section, open Bash (Git Bash on Windows) in the deployment folder
and define the `lt` alias as shown in [section 6](#6-check-that-it-works) before running these commands.

```bash
lt down
rm -rf backend/infra/data
```

Then edit `.env.delivery` if needed and start as in section 3 or 4.

### 7.5 Upgrade to a new release

1. Back up as in 7.3.
2. Way A: `git fetch --tags && git checkout <new version>`.
   Way B: `docker load -i litetask-images-<new>.tar.gz`, then replace the deployment folder's files
   with the new release's, keeping `backend/infra/data/` and `.env.delivery`.
3. Compare `.env.delivery` with the new `.env.delivery.example` for new settings, and set
   `LITETASK_IMAGE_TAG=<new version>`.
4. Start as in section 3 (`--build`) or 4 (`--no-build`).

Database migrations run automatically when the services start.

### 7.6 Build a new delivery package (maintainers)

Merge the reviewed changes first, then select the release tag or commit that contains them.
An older release archive does not pick up newer code automatically. The packaging script reads
only the selected Git revision, not uncommitted files or the images currently running locally.

From the repository root, in Bash (Git Bash on Windows):

```bash
bash scripts/package-delivery.sh <release-tag> --platform linux/amd64
```

The output is `dist/litetask-<release-tag>/`: the deployment directory, complete source archive,
container image archive and `SHA256SUMS`. Its `VERSION` identifies the selected commit and its
`IMAGES` lists the saved images. Build `linux/arm64` separately when needed.

`--skip-images` checks deployment/source assembly without building or exporting images. Its output
is not a complete offline delivery. On Windows/Linux verify checksums with `sha256sum -c SHA256SUMS`;
on macOS use `shasum -a 256 -c SHA256SUMS`. The image archive does not include your existing data,
downloaded Ollama models or private `.env.delivery`. Internet access is still required as described
in section 1. Do not distribute a local demo override or private configuration with the package.

## 8. Troubleshooting

| Symptom | Cause and fix |
|---|---|
| `required variable ... is missing a value` | A required setting is empty in `.env.delivery`. Fill it in. |
| `yaml: unknown tag !reset` or a similar parse error | Docker Compose is older than v2.24.4. Update Docker. |
| An Ollama-backed operation stalls and `lt logs ollama` shows `llama-server terminated ... signal: killed` | Give Docker at least 12 GB of memory (section 1) and restart it. |
| `ollama-init` fails, `ai-service` never starts | The models could not be downloaded. Check internet access, then start again; downloads resume. |
| `The container name "/litetask-dev-..." is already in use` | Another copy of the stack, or the team's dev stack, exists on this machine. Stop and remove it, or run this deployment on another machine. |
| `pull access denied for litetask/...` or `No such image` (way B) | The images were not loaded, or `LITETASK_IMAGE_TAG` differs from the loaded tag. Compare with `docker images 'litetask/*'`. |
| `exec format error`, or a container restarts at once (way B) | The images were built for another CPU architecture. Use way A, or ask for images for this machine. |
| `port is already allocated` | Another program uses the port. Set another one in `.env.delivery`, e.g. `FRONTEND_PORT=3001`. |
| A service is `unhealthy` after the first start | Look at `lt logs <service>`. Authentication errors after a password change mean the data was created with other passwords (see section 2 and 7.4). |
| AI Assistant or **Summarize Task** returns an error | Check `DEEPSEEK_API_KEY` and the account balance, then `lt logs ai-orchestrator`. After changing the key run `lt up -d --no-build` to apply it. |
| The website opens but login fails | Wait until `lt ps` shows the gateway and identity-service healthy; they start last. |
