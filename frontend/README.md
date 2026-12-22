# LiteTask AI Frontend

It is the frontend part of LiteTask AI application. This is an application that provides task management on the web. Users can perform several actions including login, creation of workspaces, project and tasks management, checking notifications, and some AI functionalities.

## Tech Stack

- React
- TypeScript
- Vite
- Ant Design
- React Router
- Axios
- dnd-kit

## Extra Packages

These packages were added for UI, routing, API requests, and drag-and-drop:

```bash
npm install antd @ant-design/icons axios react-router-dom @dnd-kit/core
```

## How to Run

Install dependencies:

```bash
npm install
```

Start the development server:

```bash
npm run dev
```

Then open:

```text
http://localhost:5173
```

## Docker

Build and run the standalone frontend image:

```bash
docker build -t litetask/frontend .
docker run --rm --add-host gateway-service:host-gateway -p 3000:80 litetask/frontend
```

This standalone command expects the backend gateway on host port `8080`. For
the complete application, run `docker compose up -d --build` from the
repository root instead.

## Backend API

The frontend sends requests to the backend gateway:

```text
http://localhost:8080/api/v1
```

Please make sure the backend is running before testing most features.

## Scripts

Run the existing frontend tests with `npm test` (`npm run test:watch` for watch mode).
Run `npm run lint`, `npm test`, and `npm run build` before integration. Keep the
full repository checkout so shared backend contract fixtures are available.
See the [manual acceptance guide](../backend/docs/testing/manual-acceptance.md)
for browser verification of History, citations, identity and usage dialogs.

```bash
npm run dev
```

Run the frontend locally.

```bash
npm run build
```

Build the project for production.

```bash
npm run lint
```

Check code style problems.

```bash
npm run preview
```

Preview the production build locally.

## Project Structure

```text
src/
├─ api/          API request files
├─ components/   Reusable UI components
├─ pages/        Page components
├─ router/       Route settings
├─ utils/        Common helper files
├─ App.tsx       Main app component
└─ main.tsx      App entry file
```

## Main Features

- Login and register
- Workspace management
- Project and member management
- Task board and task details
- Labels, comments, and assignees
- Notifications
- Project-scoped AI Assistant with streaming responses and confirmation cards for proposed task changes.
- AI conversation history that restores saved answers and source citations after a page refresh.
- Project Documents tab for uploading files, checking indexing status, and previewing supported documents. The AI Assistant can cite indexed documents in its answers.
- AI Usage dashboard with personal request history, token usage, and workspace quota. Workspace owners and admins can view member usage and manage member token caps.

## Notes

This frontend uses `localStorage` to store the login token. The request helper will add the token to API requests automatically.

Sprint 2 AI Usage implementation, contracts, preview scenarios and integration limits are documented in [the P6 billing README](src/features/billing/README.md). The authenticated page is `/ai-usage`; the isolated development preview is `/__dev/billing-mock`.

P6 tests read the shared JSON baseline from `../backend/contracts/fixtures/`. Commit that directory together with frontend changes; the frontend folder alone does not contain all test inputs. The samples retain the original `shared_tests` filenames and contents, and there is no separate active `team_handoff` copy.
