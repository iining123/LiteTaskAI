#!/usr/bin/env sh
set -eu

# P3 owns revisions. Starting without them would expose a misleading healthy service.
python - <<'PY'
from pathlib import Path
revisions = [p for p in Path('migrations/versions').glob('*.py') if p.name != '__init__.py']
if not revisions:
    raise SystemExit('P3 migration revisions are missing. Add the reviewed initial migration, then rebuild ai-orchestrator.')
PY
alembic upgrade head
exec "$@"
