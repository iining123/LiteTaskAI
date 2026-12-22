#!/usr/bin/env bash
# Build the offline delivery of one release: a deployment folder, an image archive and a source archive.
#
#   scripts/package-delivery.sh <tag> [--platform linux/amd64] [--skip-images]
#
# Everything comes from the git ref <tag>, never from the working tree, so local edits and private
# .env files cannot end up in the delivery. Output (dist/ is git-ignored):
#
#   dist/litetask-<tag>/
#     litetask-<tag>/                     deployment folder: compose files, env template, DEPLOY.md,
#                                         database init scripts, Ollama scripts, service configs
#     litetask-images-<tag>.tar.gz        every image the stack runs, built or pulled for --platform
#     litetask-source-<tag>.tar.gz        the full source at <tag>
#     SHA256SUMS
#
# --platform defaults to linux/amd64 (most servers). Building it on an Apple Silicon Mac uses emulation
# and is slow; pass linux/arm64 for an ARM server. --skip-images assembles the folders only.

set -euo pipefail

usage() { sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }
fail() { printf 'ERROR: %s\n' "$1" >&2; exit 1; }
step() { printf '\n==> %s\n' "$1"; }

TAG=""
PLATFORM="linux/amd64"
SKIP_IMAGES=false
while [[ $# -gt 0 ]]; do
  case "$1" in
    --platform) PLATFORM="${2:?--platform needs a value}"; shift 2 ;;
    --skip-images) SKIP_IMAGES=true; shift ;;
    -h|--help) usage ;;
    -*) fail "unknown option $1" ;;
    *) [[ -z "$TAG" ]] || fail "only one tag"; TAG="$1"; shift ;;
  esac
done
[[ -n "$TAG" ]] || usage 1

ROOT="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
cd "$ROOT"
git rev-parse --verify --quiet "$TAG^{commit}" >/dev/null || fail "$TAG is not a tag or commit in this repository"
COMMIT="$(git rev-parse --short "$TAG^{commit}")"

# The files docker-compose.yml + docker-compose.delivery.yml read from the host (see its bind mounts).
DEPLOY_FILES=(
  DEPLOY.md
  docker-compose.yml
  docker-compose.delivery.yml
  .env.delivery.example
  backend/docker-compose.dev.yml
  backend/infra/postgres/init
  backend/infra/ollama
  backend/ai-orchestrator/config
  backend/billing-service/config
)

OUT="$ROOT/dist/litetask-$TAG"
BUNDLE="$OUT/litetask-$TAG"
IMAGES="$OUT/litetask-images-$TAG.tar.gz"
SOURCE="$OUT/litetask-source-$TAG.tar.gz"
[[ ! -e "$OUT" ]] || fail "$OUT already exists; remove it first"
mkdir -p "$BUNDLE"

step "Deployment folder from $TAG ($COMMIT)"
for path in "${DEPLOY_FILES[@]}"; do
  git cat-file -e "$TAG:$path" 2>/dev/null || fail "$path is missing at $TAG"
done
git archive "$TAG" "${DEPLOY_FILES[@]}" | tar -x -C "$BUNDLE"
printf '%s\n' "$TAG ($COMMIT)" > "$BUNDLE/VERSION"

step "Source archive"
git archive --format=tar.gz --prefix="litetask-source-$TAG/" -o "$SOURCE" "$TAG"

if [[ "$SKIP_IMAGES" == false ]]; then
  command -v docker >/dev/null || fail "docker is required"
  BUILD_DIR="$(mktemp -d)"
  trap 'rm -rf "$BUILD_DIR"' EXIT
  git archive "$TAG" | tar -x -C "$BUILD_DIR"

  # Placeholder values only let Compose render the file for build and pull; nothing is started.
  ENV_FILE="$BUILD_DIR/.env.package"
  {
    echo "LITETASK_IMAGE_TAG=$TAG"
    for name in POSTGRES_PASSWORD AI_DATABASE_PASSWORD BILLING_DATABASE_PASSWORD REDIS_PASSWORD \
                RABBITMQ_PASSWORD MINIO_ROOT_PASSWORD LITETASK_JWT_SECRET DEEPSEEK_API_KEY; do
      echo "$name=packaging-placeholder"
    done
  } > "$ENV_FILE"
  compose() {
    DOCKER_DEFAULT_PLATFORM="$PLATFORM" docker compose --project-directory "$BUILD_DIR" \
      -f "$BUILD_DIR/docker-compose.yml" -f "$BUILD_DIR/docker-compose.delivery.yml" --env-file "$ENV_FILE" "$@"
  }

  step "Build the LiteTask images for $PLATFORM (tag $TAG)"
  compose build

  step "Pull the third-party images for $PLATFORM"
  compose pull --ignore-buildable

  ALL_IMAGES=()
  while IFS= read -r image; do ALL_IMAGES+=("$image"); done < <(compose config --images | sort -u)
  step "Save ${#ALL_IMAGES[@]} images"
  printf '  %s\n' "${ALL_IMAGES[@]}"
  docker save "${ALL_IMAGES[@]}" | gzip > "$IMAGES"
  printf '%s\n' "${ALL_IMAGES[@]}" > "$BUNDLE/IMAGES"
fi

step "Checksums"
# Git Bash on Windows provides sha256sum; macOS normally provides shasum.
if command -v sha256sum >/dev/null; then
  (cd "$OUT" && sha256sum ./*.tar.gz > SHA256SUMS)
elif command -v shasum >/dev/null; then
  (cd "$OUT" && shasum -a 256 ./*.tar.gz > SHA256SUMS)
else
  fail "SHA-256 tool missing: install sha256sum or shasum"
fi
cat "$OUT/SHA256SUMS"

step "Done: $OUT"
du -sh "$OUT"/* | sed 's/^/  /'
