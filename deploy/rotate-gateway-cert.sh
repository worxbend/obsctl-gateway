#!/usr/bin/env bash
# Planned relay rotation (SPEC 4.6).
#
# Create a certificate, add it with `cert add --gateway`, and wait up to 60 seconds
# for a `trust_ack pins=` line that contains the new fingerprint. That line means
# the agent stored the pin. Only then replace the edge certificate files and send
# SIGUSR1. If the line does not appear, exit before those files change.
#
# Requires OBSCTL_CONFIG_DIR, OBSCTL_CERTS_DIR, and one IPv4 argument (the relay
# certificate's subject alternative name). Optional OBSCTL_COMPOSE_PROJECT
# (default obsctl-gateway).
#
# Exit 0 on success, 1 on failure, 2 on usage.
# Success prints only the new fingerprint on stdout. Everything else goes to stderr.
# The script never prints a private key or a password.

set -Eeuo pipefail
shopt -s inherit_errexit

umask 077

readonly ack_wait_seconds=60
readonly reload_wait_seconds=30

script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
compose_file="${script_dir}/compose.yaml"
new_cert="${script_dir}/certs/new-cert.sh"

work=""
staged=""

cleanup() {
  local status=$?
  if [[ -n "${work}" && "${work}" != "/" && -d "${work}" ]]; then
    rm -rf -- "${work}"
  fi
  if [[ -n "${staged}" && -f "${staged}" ]]; then
    rm -f -- "${staged}"
  fi
  exit "${status}"
}
trap cleanup EXIT

usage() {
  printf '%s\n' "usage: OBSCTL_CONFIG_DIR=<dir> OBSCTL_CERTS_DIR=<dir> ${0##*/} <ipv4>" >&2
  printf '%s\n' "optional: OBSCTL_COMPOSE_PROJECT (default obsctl-gateway)" >&2
  printf '%s\n' "waits up to ${ack_wait_seconds}s for trust_ack, then reloads the edge" >&2
}

die() {
  printf '%s\n' "$1" >&2
  exit 1
}

require_ipv4() {
  local ip=$1
  local octet='(0|[1-9][0-9]?|1[0-9]{2}|2[0-4][0-9]|25[0-5])'
  local dotted="^${octet}(\\.${octet}){3}$"
  if [[ ! "${ip}" =~ ${dotted} ]]; then
    die "relay IP must be a dotted IPv4 address"
  fi
}

require_project() {
  local name=$1
  if [[ ! "${name}" =~ ^[a-z0-9][a-z0-9_-]{0,62}$ ]]; then
    die "OBSCTL_COMPOSE_PROJECT must be a Compose project name"
  fi
}

require_directory() {
  local label=$1
  local directory=$2
  if [[ ! -d "${directory}" ]]; then
    die "${label} is not a directory"
  fi
}

require_file() {
  local path=$1
  if [[ ! -f "${path}" ]]; then
    die "missing ${path##*/}"
  fi
}

compose() {
  # Mounts are owned by this process. The relay must be that uid, including fingerprint and cert add.
  OBSCTL_RELAY_UID="$(id -u)"
  OBSCTL_RELAY_GID="$(id -g)"
  export OBSCTL_RELAY_UID OBSCTL_RELAY_GID
  docker compose \
    --file "${compose_file}" \
    --project-directory "${script_dir}" \
    --project-name "${project}" \
    "$@"
}

# First canonical fingerprint line. Docker noise on the same stream is ignored.
fingerprint_of() {
  local raw=$1
  local line
  while IFS= read -r line; do
    if [[ "${line}" =~ ^sha256:[0-9a-f]{64}$ ]]; then
      printf '%s\n' "${line}"
      return 0
    fi
  done <<<"${raw}"
  return 1
}

# Mount the certificate alone. The one-off relay container must not see the key.
fingerprint_file() {
  local certificate=$1
  local held=""
  local output
  local found
  held="$(mktemp -d)"
  cp -- "${certificate}" "${held}/certificate.crt"
  chmod 0644 "${held}/certificate.crt"
  output="$(compose run -T --rm --no-deps --volume "${held}:/certs:ro" \
    relay fingerprint /certs/certificate.crt 2>/dev/null || true)"
  rm -rf -- "${held}"
  if ! found="$(fingerprint_of "${output}")"; then
    die "fingerprint command did not print a canonical fingerprint"
  fi
  printf '%s\n' "${found}"
}

trust_ack_seen() {
  local fingerprint=$1
  local logs
  logs="$(compose logs --no-color relay 2>/dev/null || true)"
  printf '%s\n' "${logs}" | grep -F "trust_ack pins=" | grep -F -- "${fingerprint}" >/dev/null
}

wait_for_trust_ack() {
  local fingerprint=$1
  local deadline=$((SECONDS + ack_wait_seconds))
  while (( SECONDS < deadline )); do
    if trust_ack_seen "${fingerprint}"; then
      return 0
    fi
    sleep 1
  done
  return 1
}

reload_count() {
  local logs
  logs="$(compose logs --no-color edge 2>/dev/null || true)"
  printf '%s\n' "${logs}" | grep -c "successfully reloaded config from file" || true
}

await_reload() {
  local before=$1
  local deadline=$((SECONDS + reload_wait_seconds))
  local count
  while (( SECONDS < deadline )); do
    count="$(reload_count)"
    if (( count > before )); then
      return 0
    fi
    sleep 1
  done
  return 1
}

# Copy to a sibling, then rename, so the container sees one new inode (F22).
install_file() {
  local source=$1
  local target=$2
  local mode=$3
  local pending="${target}.next"
  cp -- "${source}" "${pending}"
  chmod "${mode}" "${pending}"
  mv -f -- "${pending}" "${target}"
}

stop_before_edge() {
  printf '%s\n' "trust_ack did not arrive; edge certificate was not changed" >&2
  exit 1
}

if [[ $# -ne 1 || -z "${OBSCTL_CONFIG_DIR:-}" || -z "${OBSCTL_CERTS_DIR:-}" ]]; then
  usage
  exit 2
fi

require_ipv4 "$1"
project="${OBSCTL_COMPOSE_PROJECT:-obsctl-gateway}"
require_project "${project}"
require_directory "OBSCTL_CONFIG_DIR" "${OBSCTL_CONFIG_DIR}"
require_directory "OBSCTL_CERTS_DIR" "${OBSCTL_CERTS_DIR}"

config_dir="$(cd -- "${OBSCTL_CONFIG_DIR}" && pwd -P)"
certs_dir="$(cd -- "${OBSCTL_CERTS_DIR}" && pwd -P)"
require_file "${config_dir}/relay.yml"
require_file "${certs_dir}/relay.crt"
require_file "${certs_dir}/relay.key"
require_file "${new_cert}"

ipv4=$1
old_fingerprint="$(fingerprint_file "${certs_dir}/relay.crt")"

work="$(mktemp -d)"
pkcs12_password="$(openssl rand -hex 24)"
created="$(
  OBSCTL_PKCS12_PASSWORD="${pkcs12_password}" "${new_cert}" relay relay "${work}" "${ipv4}"
)"
unset pkcs12_password
if [[ "${created}" != *"relay.crt"* || ! -f "${work}/relay.crt" || ! -f "${work}/relay.key" ]]; then
  die "new-cert.sh did not write the relay certificate"
fi

new_fingerprint="$(fingerprint_file "${work}/relay.crt")"
if [[ "${new_fingerprint}" == "${old_fingerprint}" ]]; then
  die "the new certificate fingerprint matches the current one"
fi

staged="${config_dir}/gateway-next.crt"
cp -- "${work}/relay.crt" "${staged}"
chmod 0644 "${staged}"

compose exec -T relay obsctl-relay cert add --gateway /etc/obsctl/gateway-next.crt \
  --config /etc/obsctl/relay.yml >&2

if ! wait_for_trust_ack "${new_fingerprint}"; then
  stop_before_edge
fi

# The operator's TLS clients need this before the reload closes them (SPEC 4.6).
printf '%s\n' "${new_fingerprint}"

before_reload="$(reload_count)"
install_file "${work}/relay.crt" "${certs_dir}/relay.crt" 0644
install_file "${work}/relay.key" "${certs_dir}/relay.key" 0600
compose kill --signal USR1 edge >&2

if ! await_reload "${before_reload}"; then
  die "the edge did not reload"
fi

compose exec -T relay obsctl-relay cert remove "${old_fingerprint}" \
  --config /etc/obsctl/relay.yml >&2
