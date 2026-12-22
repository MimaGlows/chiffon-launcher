#!/usr/bin/env bash
set -euo pipefail

PINNED_COMMIT="95fefc26d3038ed7e90b73b4f8def42c3c10a352"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
SUBMODULE_DIR="${REPO_ROOT}/third_party/HMCL"
PATCH_DIR="${REPO_ROOT}/patches/hmcl"

MODE="apply"
for arg in "$@"; do
  case "${arg}" in
    --check)   MODE="check" ;;
    --apply)   MODE="apply" ;;
    --reverse) MODE="reverse" ;;
    *)
      echo "Unknown argument: ${arg}. Expected one of: --apply, --check, --reverse" >&2
      exit 2
      ;;
  esac
done

if [[ ! -e "${SUBMODULE_DIR}/.git" ]]; then
  echo "HMCL submodule not initialized at ${SUBMODULE_DIR}. Run: git submodule update --init third_party/HMCL" >&2
  exit 1
fi

CURRENT_COMMIT="$(git -C "${SUBMODULE_DIR}" rev-parse HEAD)"
if [[ "${CURRENT_COMMIT}" != "${PINNED_COMMIT}" ]]; then
  echo "HMCL submodule HEAD mismatch. Expected ${PINNED_COMMIT}, found ${CURRENT_COMMIT}" >&2
  exit 1
fi

shopt -s nullglob
PATCHES=("${PATCH_DIR}"/*.patch)
if [[ ${#PATCHES[@]} -eq 0 ]]; then
  echo "No patch files found in ${PATCH_DIR}" >&2
  exit 1
fi

case "${MODE}" in
  check)
    for patch in "${PATCHES[@]}"; do
      name="$(basename "${patch}")"
      if git -C "${SUBMODULE_DIR}" apply --reverse --check "${patch}" 2>/dev/null; then
        echo "[OK] Patch applied: ${name}"
      elif git -C "${SUBMODULE_DIR}" apply --check "${patch}" 2>/dev/null; then
        echo "[FAIL] Patch NOT applied yet (cleanly applicable): ${name}. Run: ./scripts/hmcl-patch.sh --apply" >&2
        exit 1
      else
        echo "[FAIL] Patch state drifted or conflicted for: ${name}" >&2
        exit 1
      fi
    done
    echo "[OK] HMCL submodule (${PINNED_COMMIT}) has all ${#PATCHES[@]} patch(es) cleanly applied."
    ;;
  apply)
    for patch in "${PATCHES[@]}"; do
      name="$(basename "${patch}")"
      if git -C "${SUBMODULE_DIR}" apply --reverse --check "${patch}" 2>/dev/null; then
        echo "[SKIP] Patch already applied: ${name}"
        continue
      fi
      git -C "${SUBMODULE_DIR}" apply --check "${patch}"
      git -C "${SUBMODULE_DIR}" apply "${patch}"
      echo "[APPLIED] ${name}"
    done
    ;;
  reverse)
    for (( idx=${#PATCHES[@]}-1 ; idx>=0 ; idx-- )); do
      patch="${PATCHES[idx]}"
      name="$(basename "${patch}")"
      if git -C "${SUBMODULE_DIR}" apply --check "${patch}" 2>/dev/null; then
        echo "[SKIP] Patch already reversed: ${name}"
        continue
      fi
      git -C "${SUBMODULE_DIR}" apply --reverse --check "${patch}"
      git -C "${SUBMODULE_DIR}" apply --reverse "${patch}"
      echo "[REVERSED] ${name}"
    done
    ;;
esac
